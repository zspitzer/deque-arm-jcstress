#!/usr/bin/env bash
# Adopt a round's captures as the committed baselines, so the next round's perf-matrix.py can print
# a per-leg "vs baseline" ratio.
#
#   ci/adopt-baseline.sh <dir-of-leg-artifacts> <tier> [gate ...]
#
#   gh run download 47017852506 -D test-output/legs
#   ci/adopt-baseline.sh test-output/legs smoke
#   ci/adopt-baseline.sh test-output/legs smoke scan build    # narrower
#
# Baselines are committed under baselines/<tier>/, named <arch>-<jdk>-<gate>.json. They are committed
# rather than cached because a runner is ephemeral and actions/cache has no retention guarantee; a
# cache hit that quietly misses is exactly the failure class ci/jcstress.sh exists to catch.
#
# The tier is part of the path, not the filename: a gate-tier capture is not comparable to a smoke
# capture (different forks and iterations), so diffing across tiers would be a wrong measurement
# wearing the shape of a ratio. perf.yml passes baselines/<tier> to perf-matrix.py.
#
# Nothing here runs JMH. It copies what already ran, and refuses to overwrite a baseline unless told.

set -uo pipefail

SRC="${1:-}"
TIER="${2:-}"
GATES=("${@:3}")

if [ -z "$SRC" ] || [ -z "$TIER" ]; then
	echo "usage: ci/adopt-baseline.sh <dir-of-leg-artifacts> <smoke|gate> [gate ...]" >&2
	exit 1
fi
if [ "$TIER" != smoke ] && [ "$TIER" != gate ]; then
	echo "tier must be smoke or gate, got '$TIER'" >&2
	exit 1
fi
if [ ! -d "$SRC" ]; then
	echo "no such directory: $SRC" >&2
	exit 1
fi

OUT="baselines/$TIER"
mkdir -p "$OUT"

copied=0
skipped=0
weak=0
for d in "$SRC"/*/; do
	[ -d "$d" ] || continue
	name=$(basename "$d")
	# artifact dirs are perf-<os>-<jdk>-<gate>; the gate is the last segment and the os decides the arch
	gate="${name##*-}"
	jdk=$(printf '%s\n' "${name#*-}" | grep -oE 'jdk[0-9]+' | head -1)
	# ubuntu-24.04-arm is the arm64 runner; plain ubuntu-24.04 is x86. Match on the whole segment so a
	# gate named with "arm" in it cannot be misread.
	case "$name" in
		*-arm-* | *-arm) arch=arm64 ;;
		*)               arch=x86 ;;
	 esac

	if [ -z "$gate" ] || [ -z "$jdk" ]; then
		echo "skip: '$name' does not name an arch, JDK and gate" >&2
	continue
	fi
	if [ "${#GATES[@]}" -gt 0 ]; then
		match=0
		for g in "${GATES[@]}"; do [ "$g" = "$gate" ] && match=1; done
		[ "$match" = 1 ] || continue
	fi

	src_file="$d/ci-$gate.json"
	if [ ! -f "$src_file" ]; then
		echo "skip: '$name' has no ci-$gate.json (the leg produced no capture)" >&2
		continue
	fi

	dst="$OUT/$arch-$jdk-$gate.json"
	if [ -f "$dst" ] && [ "${OVERWRITE:-0}" != 1 ]; then
		echo "skip: $dst already exists (OVERWRITE=1 to replace it)" >&2
		skipped=$((skipped + 1))
		continue
	fi
	# A baseline with no error bar is not a baseline: perf-matrix.py can print a ratio against it,
	# but can never say whether that ratio straddles 1.0, so a null scoreError silently degrades
	# every `vs baseline` cell to a bare number. Refuse it here, where the knowledge is.
	# Write aside and move only on success: json.dump("w") truncates $dst before it knows the write
	# worked, so a python failure mid-dump would leave a live committed baseline empty or half-written.
	tmp="$dst.tmp"
	if python - "$src_file" "$tmp" <<'PY'
import json, math, sys
src, dst = sys.argv[1], sys.argv[2]
recs = json.loads(open(src, encoding="utf-8").read())
keep = [{
	"benchmark": r.get("benchmarkName") or r.get("benchmark"),
	"params": r.get("params") or {},
	"primaryMetric": {
		"score": (r.get("primaryMetric") or {}).get("score"),
		"scoreError": (r.get("primaryMetric") or {}).get("scoreError"),
	},
} for r in recs if (r.get("primaryMetric") or {}).get("score") is not None]
no_err = [ r["benchmark"] for r in keep
           if not isinstance(r["primaryMetric"]["scoreError"], (int, float))
           or math.isnan(r["primaryMetric"]["scoreError"]) ]
if no_err:
	print(f"no scoreError on {len(no_err)} of {len(keep)} records", file=sys.stderr)
	sys.exit(3)
json.dump(keep, open(dst, "w", encoding="utf-8"), indent=1)
PY
		then
			mv "$tmp" "$dst"
			echo "adopt: $dst"
			copied=$((copied + 1))
		else
			rc=$?
			# Discard the scratch file, never $dst: a refusal must leave the previous capture intact.
			rm -f "$tmp"
			if [ "$rc" = 3 ]; then
				echo "skip: '$name' has no scoreError - refusing to adopt a baseline that could never print a straddle" >&2
				weak=$((weak + 1))
			else
				echo "skip: '$name' did not trim to JSON" >&2
			fi
			continue
		fi
done

echo "baselines in $OUT: $copied adopted, $skipped skipped, $weak refused for no scoreError"
[ "$copied" -gt 0 ] || { echo "::error::nothing adopted - check the artifact dir and the gate filter" >&2; exit 1; }
