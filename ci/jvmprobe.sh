#!/usr/bin/env bash
# Codegen probe for the read path: what the JIT inlined, whether it vectorized, and what the VM was
# configured with.
#
#   ci/jvmprobe.sh [gate]      (default: scan)
#
# Three captures, three different questions, because each one only answers its own:
#
#   PrintInlining  - what got inlined, and why the rest didn't. Diagnostic, needs UnlockDiagnostic.
#   LogCompilation - the per-method compile task, loop and intrinsic events.
#   UseSuperWord A/B - the ONLY reliable vectorization test on this JDK. See the note below.
#
# THE TWO DEAD ENDS THIS EXISTS TO STOP.
#
# 1. `-XX:PrintInlineRatePercent` does not exist on JDK 25 or 27 (removed upstream). Passing it fails
#    VM startup with "Unrecognized VM option", which looks like a broken script rather than a flag
#    nobody has anymore.
# 2. The compilation log does NOT contain a vectorization event on either JDK. `<vectorize>`,
#    `<vector` and `<superword` all return zero hits on a log full of JDK code where SuperWord is
#    certainly firing, so "no vectorize event" is not evidence that a loop was not vectorized.
#    Grepping that log for vectorization is a false negative waiting to happen. Vectorization is
#    measured by toggling -XX:-UseSuperWord and comparing throughput, which is what step 3 does.
#
# Output goes to test-output/analysis/jvmprobe/<gate>/ - derived probe output, never temp/ (the build
# owns that directory and the next build overwrites it).
#
# Exit: 0 if the A/B produced scores on both arms, 1 otherwise.

set -euo pipefail

GATE="${1:-scan}"
JAR="${JAR:-target/benchmarks.jar}"
OUT="${OUT:-test-output/analysis/jvmprobe}"
DIR="$OUT/$GATE"

# One sweep size, not the gate.sh sweep. This is a codegen question asked at one shape; three sizes
# multiply the inlining dump by three without adding information to it.
SIZE="${SIZE:-1000}"
CELLS="${CELLS:-ScanBench\.(hitMid|miss)$}"

JMH_OPTS=(-Djmh.ignoreLock=true -jar "$JAR" "$CELLS" -p "size=$SIZE" -f 1 -wi 2 -i 3 -w 300ms -r 300ms)

mkdir -p "$DIR"

{
	echo "# ci/jvmprobe.sh gate=$GATE cells=$CELLS size=$SIZE"
	echo "# host=$(uname -m) nproc=$(nproc 2>/dev/null || echo '?')"
	echo "# java=$(java -version 2>&1 | head -1)"
	echo "# codegen flags of interest:"
	java -XX:+UnlockDiagnosticVMOptions -XX:+PrintFlagsFinal -version 2>/dev/null \
		| sed 's/\x1b\[[0-9;]*m//g' \
		| rg -i 'MaxVectorSize|UseSuperWord|UseAVX|ArrayOperationPartialInlineSize|UseAutoVectorization|ShortRunningLongLoop|LoopPeeling' \
		| awk '{printf "#   %s = %s\n", $2, $4}'
	echo
} > "$DIR/probe.txt"

echo "== inlining =="
# PrintInlining goes to the fork's stdout. JMH interleaves its own progress into that stream, so the
# capture is raw and read with a filter rather than prettified here.
timeout -k 10 300 java -XX:+UnlockDiagnosticVMOptions -XX:+PrintInlining "${JMH_OPTS[@]}" > "$DIR/inlining.txt" 2>&1
echo "  $(wc -l < "$DIR/inlining.txt") raw lines, $(rg -c 'bench\.' "$DIR/inlining.txt" || echo 0) mention bench"

echo "== compilation log =="
timeout -k 10 300 java -XX:+UnlockDiagnosticVMOptions -XX:+LogCompilation -XX:LogFile="$DIR/compile.xml" "${JMH_OPTS[@]}" > "$DIR/compile-run.txt" 2>&1
python3 - "$DIR/compile.xml" <<'PY'
import re, sys
xml = open(sys.argv[1]).read()
tasks = [t for t in re.findall(r"<task .*?</task>", xml, re.S) if "bench." in t]
print(f"  tasks naming bench code: {len(tasks)}")
for t in tasks[:6]:
    cid = re.search(r"compile_id='(\d+)'", t).group(1)
    m   = re.search(r"method='([^']+)'", t).group(1)
    intr = sorted(set(re.findall(r"intrinsic='(\d+)'", t)))
    print(f"    cid={cid} {m}: loops={len(re.findall('<loop ', t))} intrinsics={intr}")
print("  NOTE: no <vectorize>/<vector>/<superword> tag exists in this log on JDK 25 or 27, so this")
print("        says nothing about vectorization. Read step 3 for that.")
PY

echo "== vectorization A/B =="
# Same cells, same sweep, same fork/iteration counts - only UseSuperWord differs. Read the ratio, not
# the absolutes: smoke is direction-only, and both arms run in the same round so they drift together.
OUT="$DIR" JMH_FLAGS="-XX:+UnlockDiagnosticVMOptions"                         bash ci/gate.sh smoke "$GATE" 2>&1 | tail -1
OUT="$DIR" JMH_FLAGS="-XX:+UnlockDiagnosticVMOptions -XX:-UseSuperWord"       bash ci/gate.sh smoke "$GATE" 2>&1 | tail -1

# perf-matrix.py groups a table by gate (the dir name) and labels columns by leg (dir) plus the
# capture-name variant, so both arms have to sit in ONE directory named to carry the gate.
CMP="$DIR/probe-$GATE"
rm -rf "$CMP"
mkdir -p "$CMP"
mv "$DIR/${GATE}-sw-on.json"  "$CMP/${GATE}-sw-on.json"
mv "$DIR/${GATE}-sw-off.json" "$CMP/${GATE}-sw-off.json"

# -ref takes a leg *label*, not a path: arch is whatever this probe ran on, and the gate is the dir
# name, so the ref is the sw-on leg spelled the way perf-matrix.py would name it.
REF="$( [ "$(uname -m)" = aarch64 ] && echo arm64 || echo x86 )-sw-on/jdk?/$GATE"
python ci/perf-matrix.py -ref "$REF" "$CMP/${GATE}-sw-on.json" "$CMP/${GATE}-sw-off.json" | tee "$DIR/vector-a-b.md"
