#!/usr/bin/env bash
# The jcstress leg, shared by the arm and x86 jobs.
#
#   ci/jcstress.sh <mode> <repeat> <results-dir> [knobs]
#
# Stolen from the KV spike's ci/jcstress.sh (D:/testbeds/keyvalue-holder-spike). It exists there
# for a reason that applies here verbatim: the arm job and the x86 job each carried their own copy
# of this block, and the one real bug in it - grepping the word "Forbidden" instead of the failure
# summary line - survived in BOTH copies. A fix that has to be made twice is a fix made once.
#
# THE BUG AS THIS REPO HAD IT. The job's whole summary was
#
#   grep -E "FAILED|FORBIDDEN|passed|failed" jcstress.txt | tail -40
#
# "FORBIDDEN" is an uppercase-only pattern. It does not match the outcome-table column header
# "Forbidden", and it does not match the failure summary line "Observed forbidden state". So a
# forbidden outcome printed nothing to that grep, and the job's verdict rested on `java`'s exit
# code alone. Meanwhile "passed" matched "9 passed" on every clean run, so the tail was pure
# reassurance. Three ways wrong, and nothing downstream could tell a clean run from a dirty one.
#
# Everything here is asserted, not assumed. See the two assertion blocks at the bottom.
#
# Writes (in CWD): jcstress.txt, summary.txt
# Exit: 0 clean, 1 otherwise.

set -euo pipefail

USAGE="usage: ci/jcstress.sh <mode> <repeat> <results-dir> [knobs]"
MODE="${1:?$USAGE}"
REPEAT="${2:?$USAGE}"
RESULTS="${3:?$USAGE}"
# The model's A/B sysprops, e.g. "-Ddeque.fillnofence=true". Optional, and recorded below: an arm
# run WITHOUT them tests the shipped shape, so a clean arm says nothing about the knob a round is
# asking about. This repo has two negative controls (fillnofence, novalidate) and both are
# knob-shaped, which is exactly why the header has to state which one ran.
KNOBS="${4:-}"
# Which arms to run. `filter` is the push leg's 8; `all` is the whole suite. Normalised here, next to
# KNOBS, because the header line records it - normalising below that line would print an empty value.
ARMS="${ARMS:-filter}"

JAR="jcstress/target/jcstress.jar"
if [ ! -f "$JAR" ]; then
	echo "no $JAR - run 'mvn -B -q -f jcstress/pom.xml -DskipTests package' first" >&2
	exit 1
fi

# ---- THE EXPECTED-ARM LIST IS THE FILTER, EXPANDED ------------------------------------------
# DequeStress.java holds 21 test classes and this leg runs 8 of them. The 8 are the ones a push
# pays for; the other 13 are listed below with the reason each is out, because "not selected" and
# "forgotten" look identical in an artifact.
#
# This list must be edited whenever the filter is. A stale list fails the run loudly, which is the
# correct failure: an arm silently dropped is not evidence about that arm.
EXPECTED_ARMS="ReuseEndNegativeKey ReuseFillSet ReuseFillResize
MiddleFrontShiftVsToArray MiddleBackShiftVsToArray
MiddleInsertBackVsGet MiddleInsertFrontVsGet MiddleInsertGrowth
BoundsShiftVsSize"
#
# DERIVE THIS FROM THE FILTER, NOT FROM MEMORY. The first version of this file listed
# MiddleBackShiftVsGet instead of MiddleBackShiftVsToArray - copied across from the KV spike's arm
# list rather than read off the filter below - and the assertion caught it on the first run with
# "arms named in the transcript: 8. Missing: MiddleBackShiftVsGet". The script was right and the
# list was wrong. A filter of `Middle\w+ShiftVsToArray` selects the two VsToArray classes and
# nothing else; `VsGet` is a different word. If you edit the filter, re-derive this list from it
# and check with `java -jar jcstress/target/jcstress.jar -l`.

# Deliberately out of the push leg, so nobody re-adds them by accident:
#   MiddleFrontShiftVsGet     middle shift against a point read. The followups spec's item 3 gate 1
#   MiddleBackShiftVsGet      names MiddleInsertFrontVsGet and ReuseFill* for the control, which ARE
#                             in the leg; but these two are the cells that race a middle deleteAt
#                             against a point read, which is the closest thing to the BoundsShiftVsSize
#                             cell item 3 asks for. Add them when that control is actually built.
#   ReuseFrontPositiveKey     slot reuse at the front; ReuseEndNegativeKey covers the same hazard
#   ReuseMixedPositiveKey     ditto
#   AppendPublish             append/growth publication. Fenced shape is what LDEV-6811 ships, and
#   GrowthPublish             the port spec records these as clean on both arches; keeping them on
#   PrependGrowth             every push would pay for a result that cannot change.
#   PopVsLast                 point reads either side of a remove. Covered by Reuse* for the
#   ShiftVsFirst              reuse hazard, which is the one with a fence behind it.
#   WalkVsQueue               walk semantics. LDEV-1060 / LDEV-1983 / 2523 / 3319 territory - a
#   WalkReuseDoubled          known live-walk behaviour (ACCEPTABLE_INTERESTING), not this change.
#   LazyLockAppend            concurrent-lock acquisition - a different claim
#   LazyLockPop

: > jcstress.txt
echo "# knobs=${KNOBS:-<none>}" | tee -a jcstress.txt
echo "# mode=$MODE repeat=$REPEAT results=$RESULTS arms=$ARMS" | tee -a jcstress.txt
rc=0

# Do NOT pass -c. The runner's core count is load-bearing: jcstress runs one thread per @Actor,
# and with fewer threads than an arm needs it does not error - it prints
#   "N actors: No scheduling is possible, these tests would not run."
# and skips the arm silently. -c 4 on a 2-core runner makes it print usage and exit non-zero
# before running anything, which is indistinguishable from "the arms found nothing".
# So: take what the host has, and assert the arm count below.
#
# -v is mandatory. Without it every passing arm collapses into one "N matching test results"
# line and a clean arm is indistinguishable from an arm that never ran - the same blind spot.
#
# -t is mandatory here and NOT in the KV script, which runs its full suite. This repo's suite is
# 21 arms and a stress-mode push has a 6 h job limit; the filter is what keeps the leg finite.
#
# -jvmArgs disables the flag matrix. Without it jcstress plans hundreds of configs per test (the
# workflow's own comment says ~590) and the job never finishes.
FILTER='DequeStress\.(ReuseFillSet|ReuseFillResize|ReuseEndNegativeKey|MiddleInsert\w+|Middle\w+ShiftVsToArray|BoundsShiftVsSize)'


# ---- ARMS: the push filter, or the whole suite ---------------------------------------------
# ARMS=all runs every arm in the suite, including the 13 deliberately excluded above. Dispatch only - the
# push leg pays for the 8 that can actually change with this patch. The expected list is DERIVED from
# `-l` rather than hand-listed, because a hand-typed 21-name list is how this file once ended up
# expecting MiddleBackShiftVsGet, which the filter does not select. Deriving it makes the arm-count
# assertion self-consistent: the run must name every arm the filter could have run. Below the FILTER
# assignment on purpose - above it, that assignment quietly overrode the preset.
case "$ARMS" in
	all)
		FILTER='DequeStress\.'
		EXPECTED_ARMS="$(java -jar "$JAR" -l 2>/dev/null | grep -oE 'bench\.DequeStress\.[A-Za-z]+' | sed -E 's/.*\.//' | sort | tr '\n' ' ')"
		;;
	filter)
		;;
	*)
		echo "unknown ARMS='$ARMS' - expected 'filter' or 'all'" >&2
		exit 1
		;;
esac
for i in $(seq 1 "$REPEAT"); do
	echo "=== iteration $i" | tee -a jcstress.txt
	# jcstress writes its binary archive next to the JVM - i.e. in CWD - and `-r` only moves the report.
	# That archive is the only thing re-parseable later (`-p <file>`), so it belongs beside the report
	# it describes rather than piling up in the repo root, which gitignores it and so quietly loses it.
	# Move only what this iteration produced: a bare glob sweeps archives left over from an earlier
	# run into this one's directory, which would make a run's dir claim files it never generated.
	marker=$(mktemp)
	java -jar "$JAR" \
		-v \
		-t "$FILTER" \
		-m "$MODE" \
		-jvmArgs "-XX:+UnlockDiagnosticVMOptions ${KNOBS}" \
		-r "$RESULTS/$i" 2>&1 \
		| grep -v -E '^\((ETA|Sampling|JVMs|CPUs|Results):' | tee -a jcstress.txt || rc=1
	archives=()
	while IFS= read -r f; do archives+=("$f"); done < <(
		find . -maxdepth 1 -name 'jcstress-results-*.bin.gz' -newer "$marker"
	)
	rm -f "$marker"
	if [ ${#archives[@]} -gt 0 ] && [ -d "$RESULTS/$i" ]; then
		mv "${archives[@]}" "$RESULTS/$i/"
		echo "archives: ${#archives[@]} -> $RESULTS/$i/" | tee -a jcstress.txt
	fi
done

# Summarise into a SEPARATE file: grepping a file you are appending to in the same pipeline races.
{
	echo "--- per-arm summary (mode=$MODE knobs=${KNOBS:-<none>})"
	grep -E '\[(OK|FAILED)\].*bench\.DequeStress\.' jcstress.txt || true
	echo "--- failures"
	grep -Ei 'FAILED|Observed forbidden state' jcstress.txt || true
} | tee summary.txt

# ---- THE ARM COUNT IS ASSERTED, NOT ASSUMED ------------------------------------------------
# A green run proves only what executed. jcstress's core-count skip is silent in the exit code AND
# in the "N matching test results" count, so the only evidence an arm ran is its own name in the
# transcript. Count what is named and fail loudly if the suite is short.
named=$(grep -oE '\[(OK|FAILED)\] bench\.DequeStress\.[A-Za-z]+' jcstress.txt \
	| sed -E 's/.*\.//' | sort -u)

missing=""
for a in $EXPECTED_ARMS; do
	echo "$named" | grep -qx "$a" || missing="$missing $a"
done

if [ -n "$missing" ]; then
	echo "::error::arms named in the transcript: $(echo $named | wc -w). Missing:$missing"
	echo "::error::jcstress skips arms it cannot schedule without failing. Check nproc and this line:"
	grep -B2 'would not run' jcstress.txt || echo "::error::  (no 'would not run' line - the arm may not be in the suite at all, or the filter no longer selects it)"
	echo "::error::A run that silently drops an arm is not evidence about that arm."
	exit 1
fi

echo "arm coverage: $(echo $named | wc -w) named, all $(echo $EXPECTED_ARMS | wc -w) expected arms present"

# ---- FORBIDDEN OUTCOMES --------------------------------------------------------------------
# Match 'Observed forbidden state' - the failure summary line - NOT the word "Forbidden". That
# word is also an outcome-table COLUMN header and appears in every arm's results block whether it
# fired or not, so grepping it either reports a violation on a clean run (lowercase) or reports
# nothing at all (uppercase). Both are the bug.
#
# Unlike the KV leg there is no known-failing arm to carve out: every Forbidden outcome in these
# 8 cells is a real hit, which is what the fork's 61-of-146 arm64 count under -Ddeque.fillnofence
# was measuring. If an exception to that ever appears, carve it out explicitly and name the ticket.
if grep -i 'Observed forbidden state' jcstress.txt > /dev/null; then
	echo "::error::a forbidden outcome was observed"
	grep -i 'Observed forbidden state' jcstress.txt || true
	exit 1
fi

if grep -E '\[FAILED\]' jcstress.txt > /dev/null; then
	echo "::error::a test failed"
	grep -E '\[FAILED\]' jcstress.txt || true
	exit 1
fi

# An arm can also report ACCEPTABLE_INTERESTING outcomes. Those are not failures - jcstress's own
# definition - but in a suite where every cell's outcomes were enumerated by hand, an interesting
# one is an outcome nobody predicted. Surface it, do not gate on it.
#
# Match the summary line, not the word. jcstress prints
#   (failures are non-fatal, but may miss some interesting cases)
#   Interesting tests: No matches.
# on EVERY clean run - so `grep -i Interesting`, which is what this file had first, fires always.
# Same bug family as FORBIDDEN/Forbidden above: grepping the outcome vocabulary instead of the
# line that reports a verdict. Negative-test it by reading a clean jcstress.txt.
if grep -E 'Interesting tests:' jcstress.txt | grep -qv 'No matches'; then
	echo "note: acceptable-interesting outcomes present (not a failure, but nobody predicted them):"
	grep -E 'Interesting tests:' jcstress.txt || true
fi

# rc=1 from a `tee` pipeline is the only other way out; surface it before claiming clean.
if [ "$rc" -ne 0 ]; then
	echo "::error::jcstress exited non-zero (see jcstress.txt)"
	exit "$rc"
fi

exit 0
