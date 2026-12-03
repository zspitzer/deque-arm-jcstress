#!/usr/bin/env python3
"""
Put several JMH captures into one markdown table, so a CI round can be read as a comparison
instead of as four separate logs.

Each capture is one leg: arch × JDK × round. The score column is indicative, not decision-grade -
a GitHub runner moves 10-20% between runs and items 1 and 2 of the read-path spec are 1-10 ns
changes. What this is for is spotting the shape: does arm64 differ from x86, does JDK 27 differ from
25, does a round differ from the last one. Read the deltas as direction, not as a threshold.

Usage:
  ci/perf-matrix.py [-ref <label>] [capture.json ...]

A leg label is derived from the file path: the directory name above the json file, minus the tag
prefix. `perf-ubuntu-24.04-arm-jdk27-scan/scan-smoke.json` labels as `arm64/jdk27`.

JSON parsing is used rather than the printed summary table because JMH's table columns shift with
the @Param list, so a positional parse breaks as soon as a cell gains a parameter.
"""
import json
import sys
from pathlib import Path


def label(path: Path) -> str:
	"""leg label from the path: dir name above the json, reduced to arch + JDK + gate"""
	name = path.parent.name
	arch = "arm64" if "arm" in name else "x86"
	jdk = ""
	for part in name.split("-"):
		if part.startswith("jdk"):
			jdk = part
	# the gate comes from the artifact dir name (perf-<os>-jdk<N>-<gate>), not the file stem - the capture is always
	# named ci-<gate>.json, so splitting the stem yields "ci" for every leg and silently collapses the columns
	gate = name.rsplit("-", 1)[-1]
	# A probe round puts two captures of the same gate in one directory and distinguishes them by capture
	# name (scan-sw-on.json vs scan-sw-off.json). The variant rides on the arch segment, not the gate
	# slot, because main() keys its tables on the last segment and drops it from the column name - a
	# variant there would split one gate into two tables, each compared against itself.
	# CI captures are named ci-<gate>.json, so the stem carries no variant and the CI label is unchanged.
	stem = path.stem
	variant = stem[len(gate) + 1:] if stem.startswith(gate + "-") else ""
	return f"{arch}{'-' + variant if variant else ''}/{jdk or 'jdk?'}/{gate}"


def rows(path: Path):
	"""(bench, params key, score, error) from a JMH JSON result record"""
	for r in json.loads(path.read_text(encoding="utf-8")):
		b = r.get("benchmarkName") or r.get("benchmark")
		pm = r.get("params") or {}
		key = ",".join(f"{k}={v}" for k, v in sorted(pm.items()))
		m = r.get("primaryMetric") or {}
		score = m.get("score")
		if score is None:
			continue
		yield b, key, score, m.get("scoreError")


def short(key: str) -> str:
	"""Display form of a params key. size=100000 dominates the column, and 100k reads as a shape"""
	parts = []
	for kv in key.split(","):
		k, _, v = kv.partition("=")
		if v.isdigit() and int(v) >= 1000 and int(v) % 1000 == 0:
			v = f"{int(v) // 1000}k"
		parts.append(f"{k}={v}")
	return ",".join(parts)


def mark(value: float | None, base: float | None, fmt: str) -> str:
	"""A score cell, with the ratio against the ref folded into it rather than in a column of its own"""
	if value is None:
		return "n/a"
	if not base:
		return f"{value:{fmt}}"
	d = value / base
	# a ratio inside the runner's own noise band is reported as such rather than read as a finding
	return f"{value:{fmt}} ({d:.2f}×)" + (" *noise*" if abs(d - 1.0) < 0.10 else "")


def header(order: list[str]) -> str:
	# One column list feeds both rows, so the separator can never drift from the header - it had an
	# extra `---` when the delta columns were counted separately, which made the whole table render as text.
	cols = ["cell", "params"] + order
	return "| " + " | ".join(cols) + " |\n| " + " | ".join(["---", "---"] + ["---:" for _ in cols[2:]]) + " |"


def main(argv: list[str]) -> int:
	ref = None
	files = []
	i = 0
	while i < len(argv):
		if argv[i] == "-ref":
			ref = argv[i + 1]
			i += 2
		else:
			files.append(Path(argv[i]))
			i += 1

	if not files:
		print("usage: ci/perf-matrix.py [-ref <label>] capture.json ...", file=sys.stderr)
		return 2

	legs = {}
	for f in files:
		leg = label(f)
		per = {}
		for b, key, score, err in rows(f):
			per[(b, key)] = (score, err)
		if per:
			legs[leg] = per

	if not legs:
		print("no primary metrics found in any capture", file=sys.stderr)
		return 1

	# One table per gate. Each leg runs a single gate, so one grid across all eight legs put n/a in
	# every other column of a row and, worse, made the ref the first leg in alphabetical order - which
	# for a scan row is a build leg that never measured it, so base was None and no ratios were printed
	# at all. A leg is `arch/jdk/gate`; the gate names the table, so the column labels drop it.
	gates = sorted({leg.split("/")[-1] for leg in legs})
	# Cells whose score is one invocation of a loop over `size` elements, so the raw column is a blended total.
	# Listed explicitly rather than guessed from the method name: `ReadBench.indexedLoop` is also a loop but its
	# score is already meaningful as-is, and dividing it would invent a number nobody asked for.
	loop_cells = {"appendLoop"}

	print("## perf matrix")
	print()
	print(f"{len(legs)} legs across {len(gates)} gate{'s' if len(gates) > 1 else ''}. Scores are **indicative**, not "
		"decision-grade: a GitHub runner moves 10-20% between runs, so read the ratios as direction, not as a threshold.")

	for gate in gates:
		group = sorted(leg for leg in legs if leg.split("/")[-1] == gate)
		# -ref may name a leg with its gate or without it, so `arm64/jdk25` anchors every gate's table
		# to the same host - which is the only comparison worth reading across two tables
		r = next((l for l in group if l == ref or l.rsplit("/", 1)[0] == ref), None)
		if r:
			group.remove(r)
			group.insert(0, r)
		cells = sorted({k for leg in group for k in legs[leg]})
		names = [l.rsplit("/", 1)[0] for l in group]

		print()
		print(f"### {gate}")
		print()
		print(f"{len(group)} legs · ref `{group[0]}`")
		print()
		print(header(names))
		for b, key in cells:
			scores = [legs[leg].get((b, key), (None, None))[0] for leg in group]
			base = scores[0]
			cells_txt = [mark(s, None if i == 0 else base, ".1f") for i, s in enumerate(scores)]
			print(f"| `{b.split('.')[-1]}` | `{short(key)}` | {' | '.join(cells_txt)} |")

		if any(b.split(".")[-1] in loop_cells for b, _ in cells):
			print()
			print("#### per element (score / size)")
			print()
			print("`BuildBench.appendLoop` scores the whole build, so this is the only way to read a per-append cost out")
			print("of it. It is still blended with growth copies - a pre-sized append cell would separate allocation")
			print("cost from reallocation, and that split is what a `DEFAULT_CAP` decision actually needs.")
			print()
			print(header(names))
			for b, key in cells:
				if b.split(".")[-1] not in loop_cells:
					continue
				n = int(key.split("size=")[1].split(",")[0]) if "size=" in key else 0
				if not n:
					continue
				per = []
				for s in [legs[leg].get((b, key), (None, None))[0] for leg in group]:
					per.append(None if s is None else s / n)
				base = per[0]
				cells_txt = [mark(v, None if i == 0 else base, ".2f") for i, v in enumerate(per)]
				print(f"| `{b.split('.')[-1]}` | `{short(key)}` | {' | '.join(cells_txt)} |")

	return 0


if __name__ == "__main__":
	sys.exit(main(sys.argv[1:]))
