#!/usr/bin/env bash
# Retained bytes of each array shape, via JOL GraphLayout. Bytes, not nanoseconds - nothing here says anything about
# throughput, and the scan path is not in question.
#
# Read the DELTAS column, not the absolutes: values are shared Integer instances across a row, so the value cost cancels
# out of every delta and a delta is struct overhead plus slots only.
#
# Output lands in test-output/analysis/ as a capture with a host header, the same discipline as ci/gate.sh: a probe run
# by hand drifts, and a byte count recorded against no VM mode is not comparable to one that has a mode.
set -euo pipefail

ROOT="${1:-/d/testbeds/array-deque}"
JOL="${JOL:-/d/work/java/jol/jol-cli/target/jol-cli.jar}"
OUT="${OUT:-$ROOT/test-output/analysis}"
TAG="${TAG:-shapes-jol}"
CAPTURE="$OUT/$TAG.txt"

# Compressed oops is the mode everything else here was measured in. Flipping it changes every absolute by roughly a
# pointer's worth per reference, so it is recorded rather than assumed.
COMPRESSED="${COMPRESSED:-on}"
case "$COMPRESSED" in
	off) OOPS_FLAGS="-XX:-UseCompressedOops" ;;
	*)   OOPS_FLAGS="" ;;
esac

[ -f "$JOL" ] || { echo "no JOL agent at $JOL - build it, or set JOL=<path>" >&2; exit 1; }

CLASSES="$ROOT/test-output/jol/classes"
SRC="$ROOT/test-output/jol/JolShapes.java"

# Windows JVMs do not understand Git Bash's /d/... paths anywhere inside -cp, so every path handed to java or javac goes
# through cygpath -w first. Java's -cp separator is ';' in both tools - using ':' between Windows paths quietly gives
# javac one bogus entry, which reads as "cannot find symbol GraphLayout" rather than as a broken classpath. The spec's
# "javac needs ':'" note only holds in the MSYS-path form, where the wrapper translates and normalises.
win() { cygpath -w "$1" 2>/dev/null || printf '%s' "$1"; }
CP_JAVAC="$(win "$ROOT/target/classes");$(win "$JOL")"
CP_JAVA="$(win "$CLASSES");$(win "$ROOT/target/classes");$(win "$JOL")"

mkdir -p "$CLASSES" "$OUT"
# -d and the source path need the same conversion as -cp - the same bug, one step earlier: Windows javac refuses an
# MSYS path for -d, which aborts before the header is written and leaves the previous run's capture looking like the
# current one.
javac -cp "$CP_JAVAC" -d "$(win "$CLASSES")" "$(win "$SRC")"

{
	echo "# ci/jol.sh tag=$TAG compressedOops=$COMPRESSED"
	echo "# host=$(uname -m) nproc=$(nproc 2>/dev/null || echo '?')"
	echo "# java=$(java -version 2>&1 | head -1)"
	echo "# jvm_flags=$OOPS_FLAGS"
	echo "# jol=$JOL"
	echo
} | tee "$CAPTURE"

RC=0
java $OOPS_FLAGS -javaagent:"$(win "$JOL")" \
	-cp "$CP_JAVA" \
	bench.JolShapes >> "$CAPTURE" 2>&1 || RC=$?

# Same guard as gate.sh: an empty capture is not a measurement. The header row is fixed, so look for it.
if ! grep -q 'shape bytes' "$CAPTURE"; then
	echo "::error::capture $CAPTURE has no JOL output - the probe did not run"
	exit 1
fi

echo "done. RC=$RC  $CAPTURE"
exit "$RC"
