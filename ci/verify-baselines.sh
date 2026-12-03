#!/usr/bin/env bash
# Check the committed baselines against the contract ci/adopt-baseline.sh writes and
# ci/perf-matrix.py reads. They are committed by hand, so the two failure modes nobody
# else catches are a file adopted from a capture that predates the scoreError rule, and a
# file copied into the wrong tier directory or under the wrong gate name.
#
#   ci/verify-baselines.sh
#
# Exit 1 on any violation. Failing fast is the point: a weak baseline degrades every
# `vs baseline` cell to a bare ratio that looks decision-grade.

set -uo pipefail

python - "smoke" "gate" <<'PY'
import json, sys, os, glob

tiers = sys.argv[1:]
fail = []
# tier/gate -> the set of (benchmark, params) every baseline for it measured, and the record count.
# Tier is part of the key on purpose: smoke and gate run different sweeps, so pooling them would
# make the record-count check below a false failure the moment a tier changes its sweep.
cells = {}

for tier in tiers:
    for path in sorted(glob.glob(f"baselines/{tier}/*.json")):
        stem = os.path.basename(path)[:-5]
        parts = stem.split("-")
        if len(parts) != 3:
            fail.append(f"{path}: name is not <arch>-<jdk>-<gate>")
            continue
        arch, jdk, gate = parts
        if arch not in ("arm64", "x86"):
            fail.append(f"{path}: arch '{arch}' is not arm64 or x86")
        if not jdk.startswith("jdk"):
            fail.append(f"{path}: jdk segment '{jdk}' is not jdkNN")

        try:
            recs = json.loads(open(path, encoding="utf-8").read())
        except (json.JSONDecodeError, UnicodeDecodeError) as exc:
            fail.append(f"{path}: unreadable JSON ({exc})")
            continue
        if not recs:
            fail.append(f"{path}: no records")
            continue

        for i, r in enumerate(recs):
            if set(r) != {"benchmark", "params", "primaryMetric"}:
                fail.append(f"{path}: record {i} keys are {sorted(r)}, not the trimmed set")
                continue
            pm = r["primaryMetric"] or {}
            if set(pm) != {"score", "scoreError"}:
                fail.append(f"{path}: record {i} primaryMetric keys are {sorted(pm)}")
                continue
            score, err = pm.get("score"), pm.get("scoreError")
            if score is None or not isinstance(score, (int, float)):
                fail.append(f"{path}: record {i} has no numeric score")
                continue
            # nan is JMH's own "no error bar" value, so it is a violation rather than a 0.
            if err is None or not isinstance(err, (int, float)) or err != err:
                fail.append(f"{path}: record {i} has no scoreError - re-adopt, don't hand-edit")

            bench = r["benchmark"] or ""
            key = (bench, tuple(sorted((r.get("params") or {}).items())))
            bucket = cells.setdefault(f"{tier}/{gate}", {"cells": set(), "counts": {}})
            bucket["cells"].add(key)
            bucket["counts"][path] = len(recs)

# Gates are not named after the bench class - `read` and `bulk` both ride on ReadBench - so the
# cross-check is that two gates in the same tier do not measure the identical cell set: that is what
# a file copied in under the wrong gate name looks like. Only within a tier - across tiers the cell
# set is expected to repeat, because a tier is the same sweep at a different cost.
by_tier = {}
for bucket_key, bucket in cells.items():
    tier_, gate_ = bucket_key.split("/", 1)
    by_tier.setdefault(tier_, {})[gate_] = frozenset(bucket["cells"])
for tier_, gates in sorted(by_tier.items()):
    same = {}
    for gate_, c in gates.items():
        same.setdefault(c, []).append(gate_)
    for c, g in sorted(same.items(), key=lambda kv: -len(kv[1])):
        if len(g) > 1:
            fail.append(f"{tier_}: gates {sorted(g)} measure the same {len(c)} cells - one is mis-named")

# Within one gate, every baseline must carry the same sweep: a differing record count means a file
# adopted from a round that ran different sizes, whose ratio would be against the wrong denominator.
# Within one tier and gate, every baseline must carry the same sweep: a differing record count means
# a file adopted from a round that ran different sizes, whose ratio would be against the wrong
# denominator.
for bucket_key, bucket in sorted(cells.items()):
    counts = bucket["counts"]
    if len(set(counts.values())) > 1:
        fail.append(f"'{bucket_key}' baselines disagree on record count: {sorted(counts.items())}")

if fail:
    for f in fail:
        print(f"  FAIL {f}", file=sys.stderr)
    print(f"baselines: {len(fail)} violation(s)", file=sys.stderr)
    sys.exit(1)

files = [p for tier in tiers for p in glob.glob(f"baselines/{tier}/*.json")
         if os.path.basename(p)[:-5].count("-") == 2]
print(f"baselines ok: {len(files)} files, all records trimmed and carrying scoreError")
PY
