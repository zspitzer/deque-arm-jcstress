#!/usr/bin/env bash
# The gate runner: one cell set, fixed flags, a host header, and a baseline to diff against.
#
#   ci/gate.sh <arm> [gate]
#
# Stolen from the KV spike's ci/gate.sh, and it exists for the same reason: a followups item is
# re-run over and over - before a change, after a change, again on another host - and every
# hand-typed run drifts. Fork count, iterations, the size sweep and the cell filter all change
# between runs, and then two captures are not the same measurement. This makes "same cells, same
# host, same flags" mechanical instead of remembered.
#
# Two arms, deliberately different costs:
#
#   ci/gate.sh smoke [gate]   -f 1 -wi 2 -i 3   (~40s)  direction only
#   ci/gate.sh gate  [gate]   -f 3 -wi 3 -i 8   (~7 min) a decision
#
# **Never make a decision from smoke.** It tells you which way a change moved, not how far.
#
# The header is not decoration. Every capture states its knobs, its flags and the vector config,
# because ArrayOperationPartialInlineSize defaults to 0 and System.arraycopy inlining is what makes
# the compaction shapes win - so a capture without it is not comparable to one with it.
#
#   ci/gate.sh smoke scan                 # direction on the item 1 cells
#   ci/gate.sh gate scan                  # a decision on the item 1 cells
#   ci/gate.sh baseline scan              # adopt the current capture as the baseline
#   KNOBS='-Darray.scanPlain=true' ci/gate.sh gate scan    # the knob shape, not the shipped one
#
# -Darray.scanPlain is read by DequeArr.scan() and is the only knob the scan arm responds to. The scan cells carry a
# `sync` axis, and item 1 needs both halves as separate rounds: sync trades n barriers for one fence, !sync drops them.
# Other arms ignore it silently, so a scan knob on a read or bulk round measures the shipped shape.
#   TAG=before ci/gate.sh gate scan       # name the capture
#
# Writes (in OUT): <tag>.txt, and <gate>-baseline.txt when adopting one.
# Exit: 0 measured something, 1 otherwise.

set -euo pipefail

ARM="${1:-gate}"
GATE="${2:-scan}"
JAR="${JAR:-target/benchmarks.jar}"
TAG_SRC="${TAG:-}"
OUT="${OUT:-test-output/analysis}"
# KNOBS is the model's sysprop axis, kept separate from JMH_FLAGS so a JVM-flag probe and a
# code-shape A/B stay distinguishable in the header.
JVM_FLAGS="${JMH_FLAGS:-} ${KNOBS:-}"
# SWEEP_CALLER records whether the caller picked a sweep before the gate case below assigns one, so the
# band narrowing can be a default rather than a hard override.
SWEEP_CALLER="${SWEEP:-}"

case "$ARM" in
	smoke)    F=1; WI=2; I=3; W=300ms; R=300ms ;;
	# band: the fast arm. Smaller windows and the CFML-size sweep only, so a knob A/B costs minutes, not
	# the ~33 min a gate scan round now takes. Ratios against -ref are valid here because both shapes ran
	# on the same host in the same tier; absolute ns are not comparable to a gate capture.
	band)     F="${F:-2}"; WI="${WI:-2}"; I="${I:-4}"; W="${W:-250ms}"; R="${R:-250ms}" ;;
	# the baseline arm copies an accepted capture into the baseline file and runs no JMH
	baseline) OUT_COPY=1 ;;
	*) echo "unknown arm '$ARM' (smoke|band|gate|baseline)" >&2; exit 1 ;;

esac

# The cell sets. Each is one question. JMH takes the regex as a positional argument - there is no
# The sweep is one decision, not four, and a caller's SWEEP is not clobbered by it: the gate case below
# only assigns CELLS, so `SWEEP=30 ci/gate.sh band scan` narrows the run instead of being ignored. The
# default is the full five-point list; band narrows it after the case.
SWEEP="${SWEEP:-10,30,100,1000,100000}"
# -re/-regex - and a filter typed through cmd.exe splits on the '|', so this runs java from bash.
case "$GATE" in
	# The read-path followups spec's item 1: scan() pays getAcquire per element. The four cells differ
	# ONLY in where the target is, so the delta between hitFirst and miss is the walk, not the loop.
	# synclist is the monitor-based comparison: it holds the list lock for the whole scan, so it is
	# the shape a plain-load rewrite is being measured against, not a variant of it.
	#
	# The small-array band (30, 100) is the point of the sweep: most CFML arrays are tens of elements, so a
	# per-element claim that only shows up at 1000 is measuring a shape the language rarely builds. 10 is fixed
	# overhead, 100000 the scaling extrapolation, and 1000 stays because it is the last size where the walk is
	# still clean of magic. At 30 and 100 a scan is 6-20 ns against a ~1.5 ns call cost, i.e. the narrow band
	# where a per-element cost is separable from call overhead at all.
	#
	# The scan cells carry a `sync` axis (2 arms). plain and synclist ignore it, so each of those is measured
	# twice for the same answer - kept on purpose: the pair reading identical is a free noise control, and it
	# is the validity check that says a moving deque row is not the host drifting under both arms.
	scan)     CELLS='ScanBench\.(hitFirst|hitMid|hitLast|miss)$' ;;
	# The point read: deque against the list it replaces. This is the cell the port was justified on.
	read)     CELLS='ReadBench\.(get|indexedLoop|iterate)$' ;;
	# The bulk read through range(): duplicate()/toArray() ride on this.
	bulk)     CELLS='ReadBench\.(iterate)$' ;;
	# Append-shaped accumulation: arr = [], then append in a loop, request-local. BuildBench scores the whole
	# build, so the per-append number is score/size and ci/perf-matrix.py derives it. appendPresized builds into
	# an array already sized to the final length, so the delta against appendLoop is reallocation cost rather
	# than append cost - the split a DEFAULT_CAP decision needs and appendLoop cannot give on its own.
	build)    CELLS='BuildBench\.(appendLoop|appendPresized)$' ;;
	*) echo "unknown gate '$GATE' (scan|read|bulk|build)" >&2; exit 1 ;;
esac

# band is the fast arm, so it runs the CFML-size sweep only: 10 is fixed overhead, 30 and 100 are where
# a per-element cost is separable from call overhead at all. 1000 and 100000 are scaling points the gate
# tier already captures, and keeping them is most of the wall clock a knob round does not need. An
# explicit SWEEP from the caller still wins, because narrowing is a default, not a policy.
if [ "$ARM" = band ] && [ -z "$SWEEP_CALLER" ]; then SWEEP="10,30,100"; fi

if [ ! -f "$JAR" ]; then
	echo "no $JAR - run 'mvn -B -q -DskipTests package' first" >&2
	exit 1
fi

# Fail before the forks, not after them. The zero-Result check at the end catches the same condition, but
# only once the arm has burned its full wall clock. A typo'd cell name should cost a second, not 30 minutes,
# and the count also goes in the header so the capture records the scale of the run.
LIST=$(java -jar "$JAR" -l "$CELLS" 2>/dev/null | grep -c '^bench\.' || true)

IFS=',' read -ra SW <<< "$SWEEP"
CONFIGS=$(( LIST * ${#SW[@]} ))
if [ "${LIST:-0}" -eq 0 ]; then
	echo "gate '$GATE' matched 0 benchmarks with filter '$CELLS' - nothing was run" >&2
	exit 1
fi
echo "# cells=$LIST configs=$CONFIGS (cells x ${#SW[@]} sweep sizes)"

mkdir -p "$OUT"

if [ "${OUT_COPY:-}" = 1 ]; then
	# the baseline is a copy of the last accepted gate capture, not of an arm named `baseline`
	src="$OUT/${TAG_SRC:-$GATE-gate}.txt"
	[ -f "$src" ] || { echo "no capture at $src" >&2; exit 1; }
	cp "$src" "$OUT/$GATE-baseline.txt"
	echo "baseline: $OUT/$GATE-baseline.txt"
	exit 0
fi

TAG="${TAG_SRC:-$GATE-$ARM}"
CAPTURE="$OUT/$TAG.txt"
{
	echo "# ci/gate.sh arm=$ARM gate=$GATE"
	echo "# host=$(uname -m) nproc=$(nproc 2>/dev/null || echo '?')"
	echo "# java=$(java -version 2>&1 | head -1)"
	echo "# cpu=$({ grep -m1 'model name' /proc/cpuinfo 2>/dev/null | cut -d: -f2; } 2>/dev/null | tr -s ' ' || echo '?')$(sysctl -n machdep.cpu.brand_string 2>/dev/null || true)"
	echo "# vector_flags=$(java $JVM_FLAGS -XX:+UnlockDiagnosticVMOptions -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E '^( *)intx MaxVectorSize|^( *)bool UseSuperWord|^( *)int UseAVX|^( *)intx ArrayOperationPartialInlineSize' | awk '{print $2 "=" $4}' | tr '\n' ' ')"
	echo "# jvm_flags=${JVM_FLAGS:-<none>}"
	echo "# knobs=${KNOBS:-<none>}"
	echo "# sweep=$SWEEP"
	# an impl filter is a different run, not a smaller one: the count above is cells x sizes and says nothing
	# about which impls were selected, so state it here next to the knobs.
	echo "# impl=${IMPL:-all}"
	echo "# cells=$CELLS"
	echo "# forks=$F warmup=$WI x $W, measure=$I x $R"
	echo
} | tee "$CAPTURE"

RC=0
# verify.bat runs JMH too and leaves jmh.lock behind, which a second run refuses without this
java $JVM_FLAGS -Djmh.ignoreLock=true -jar "$JAR" "$CELLS" \
	-p "size=$SWEEP" ${IMPL:+-p "impl=$IMPL"} \
	-f "$F" -wi "$WI" -i "$I" -w "$W" -r "$R" \
	-prof gc -rf json -rff "$OUT/$TAG.json" >> "$CAPTURE" 2>&1 || RC=$?

# A clean exit code is not evidence that anything was measured: a filter matching nothing leaves an
# empty capture, and JMH's "No matching benchmarks" goes to the log rather than failing the process.
# A gate that measured nothing has to say so, the same way ci/jcstress.sh asserts the arm count.
if ! grep -q '^Result ' "$CAPTURE"; then
	echo "::error::capture $CAPTURE has zero Result rows - the filter matched nothing"
	echo "::error::cells=$CELLS  sweep=$SWEEP"
	exit 1
fi

echo "done. RC=$RC  $CAPTURE"
if [ -f "$OUT/$GATE-baseline.txt" ]; then
	echo "baseline: $OUT/$GATE-baseline.txt  (diff -u against $CAPTURE)"
else
	echo "no baseline yet. adopt this capture with: TAG=$TAG ci/gate.sh baseline $GATE"
fi
exit "$RC"
