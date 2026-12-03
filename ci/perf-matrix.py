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
	"""leg label from the path: dir name above the json, reduced to arch + JDK"""
	name = path.parent.name
	arch = "arm64" if "arm" in name else "x86"
	jdk = ""
	for part in name.split("-"):
		if part.startswith("jdk"):
			jdk = part
	# the gate comes from the artifact dir name (perf-<os>-jdk<N>-<gate>), not the file stem - the capture is always
	# named ci-<gate>.json, so splitting the stem yields "ci" for every leg and silently collapses the columns
	gate = name.rsplit("-", 1)[-1]
	return f"{arch}/{jdk or 'jdk?'}/{gate}"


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
	return "| " + " | ".join(cols) + " |\n| " + " | ".join("---" for _ in cols) + " |"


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

	order = sorted(legs)
	if ref and ref in order:
		order.remove(ref)
		order.insert(0, ref)

	cells = sorted({k for per in legs.values() for k in per})

	# The first leg is the ref. Every other cell carries its own ratio inside the score, so a 4-leg matrix has
	# four columns and each one reads as "this leg, and how far it is from the ref" - separate `vs <ref>` columns
	# all looked identical, which made the ratios impossible to attribute
	print("## perf matrix")
	print()
	print(f"{len(order)} legs · ref `{order[0]}` · scores are **indicative**, not decision-grade: a GitHub runner moves 10-20% between runs, so read the deltas as direction, not as a threshold.")
	print()
	print(header(order))
	for b, key in cells:
		scores = [legs[leg].get((b, key), (None, None))[0] for leg in order]
		base = scores[0]
		cells_txt = [mark(s, None if i == 0 else base, ".1f") for i, s in enumerate(scores)]
		print(f"| `{b.split('.')[-1]}` | `{key}` | {' | '.join(cells_txt)} |")

	# Cells whose score is one invocation of a loop over `size` elements, so the raw column is a blended total.
	# Listed explicitly rather than guessed from the method name: `ReadBench.indexedLoop` is also a loop but its
	# score is already meaningful as-is, and dividing it would invent a number nobody asked for.
	loop_cells = {"appendLoop"}
	if any(b.split(".")[-1] in loop_cells for b, _ in cells):
		print()
		print("### Per element (score / size)")
		print()
		print("`BuildBench.appendLoop` scores the whole build, so this is the only way to read a per-append cost out")
		print("of it. It is still blended with growth copies - a pre-sized append cell would separate allocation")
		print("cost from reallocation, and that split is what a `DEFAULT_CAP` decision actually needs.")
		print()
		print(header(order))
		for b, key in cells:
			if b.split(".")[-1] not in loop_cells:
				continue
			n = int(key.split("size=")[1].split(",")[0]) if "size=" in key else 0
			if not n:
				continue
			per = []
			for s in [legs[leg].get((b, key), (None, None))[0] for leg in order]:
				per.append(None if s is None else s / n)
			base = per[0]
			cells_txt = [mark(v, None if i == 0 else base, ".2f") for i, v in enumerate(per)]
			print(f"| `{b.split('.')[-1]}` | `{key}` | {' | '.join(cells_txt)} |")

	return 0


if __name__ == "__main__":
	sys.exit(main(sys.argv[1:]))
