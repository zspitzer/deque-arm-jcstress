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



def base_label(stem: str) -> str:
	"""leg label for a committed baseline, whose file is named `<arch>-<jdk>-<gate>.json`. Baselines are
	committed, not downloaded, so they have no artifact directory to read the leg from."""
	parts = stem.split("-")
	arch = "arm64" if parts[0].startswith("arm") else "x86"
	jdk = next((p for p in parts if p.startswith("jdk")), "")
	return f"{arch}/{jdk or 'jdk?'}/{parts[-1]}"


def leg_knobs(path: Path) -> str | None:
	"""the code shape this capture ran with, read from the `# knobs=` line of its sibling .txt header.
	None means there was no header to read, which is unknown rather than knob-less."""
	try:
		head = path.with_suffix(".txt").read_text(encoding="utf-8", errors="replace")[:2000]
	except OSError:
		return None
	line = next((l for l in head.splitlines() if l.startswith("# knobs=")), None)
	return line[len("# knobs="):].strip() if line is not None else None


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


# A score whose own error bar is this fraction of its value gets a marker, per the followups spec's
# measurement protocol: a soft measurement should not look as precise as a hard one.
ERR_MARK = 0.05
# The band a ratio has to clear before it reads as a finding, independent of JMH's own error bar:
# the runner moves this much between rounds, and no amount of error propagation fixes that.
NOISE_BAND = 0.10
# The three markers, and the legend that explains them. Words take up more room than the number the
# cell is actually reporting, so they are symbols defined once here and stated once in the header.
SOFT = "\u00b1"        # JMH's own error bar is >= ERR_MARK of the score
NOISE = "\u2248"       # the move is smaller than a runner's round-to-round spread
STRADDLE = "\u226e"     # the propagated confidence interval crosses 1.0
LEGEND = "Markers: `±N%` JMH error bar above N% of the score · `≈` ratio inside the runner's ~10% noise band · `≶` propagated error straddles 1.0, so the direction is unknown."

def short(key: str) -> str:
	"""Display form of a params key. size=100000 dominates the column, and 100k reads as a shape"""
	parts = []
	for kv in key.split(","):
		k, _, v = kv.partition("=")
		if v.isdigit() and int(v) >= 1000 and int(v) % 1000 == 0:
			v = f"{int(v) // 1000}k"
		parts.append(f"{k}={v}")
	return ",".join(parts)


def score(value: float) -> str:
	"""A ns score, to three significant figures - decimals only carry information while they are holding one. A
	GitHub runner moves 10-20% between runs, so a digit below about one tenth of the value is decoration, not
	data: 1,330,481.5 and 1.33M say the same thing, and only the second one fits in a column. Small cells keep
	their decimals, which is the whole reason it is significant figures rather than fixed precision - items 1
	and 2 of the followups spec are 1-10 ns changes, and 2.90 has to stay 2.90."""
	if value >= 1_000_000:
		# Three decimals at the M end, not the sig-fig rule: at 1.3M ns, "1.33M" and "1.31M" both round away the
		# part that distinguishes the arm64 and x86 legs of the same cell, and the whole-build cells are exactly
		# where that difference is worth reading without mentally multiplying the suffix back out.
		return f"{value / 1_000_000:.3f}M"
	if value >= 1000:
		scaled, suffix = value / 1000, "k"
	else:
		scaled, suffix = value, ""
	digits = len(str(int(abs(scaled))))
	return f"{scaled:.{max(0, 3 - digits)}f}{suffix}"


def mark(value: tuple[float | None, float | None] | None, base: tuple[float | None, float | None] | None) -> str:
	"""A score cell, with the ratio against the ref folded into it rather than in a column of its own.
	The `err` is JMH's own error bar, which is a different thing from the runner's round-to-round
	drift and therefore gets a different marker: `±N%` means the measurement itself is soft, `≈`
	means the move is smaller than the host's spread, `≶` means the two cells' error bars together
	cannot tell you which way it went."""
	if value is None:
		return "n/a"
	s, e = value
	cell = score(s)
	if e and s and e / s >= ERR_MARK:
		cell += f" {SOFT}{100 * e / s:.0f}%"
	if not base:
		return cell
	b, be = base
	d = s / b
	# Propagate both error bars, so a ratio only reads as a finding when neither cell's own
	# confidence interval crosses 1.0. This is a floor on the uncertainty, not a bound: the two
	# cells being compared usually come from different captures, and the runner's drift is not
	# in JMH's error term - that is what the NOISE marker is for.
	rel = ((e / s) ** 2 + (be / b) ** 2) ** 0.5 if (e and be) else None
	if rel is not None and d * (1 - rel) <= 1.0 <= d * (1 + rel):
		return f"{cell} ({d:.2f}× {STRADDLE})"
	# a ratio inside the runner's own noise band is reported as such rather than read as a finding
	return f"{cell} ({d:.2f}×)" + (f" {NOISE}" if abs(d - 1.0) < NOISE_BAND else "")


def ratio_mark(now: tuple[float | None, float | None], base: tuple[float | None, float | None]) -> str:
	"""A ratio cell on its own, for the `vs baseline` table: same uncertainty arithmetic as `mark()`,
	without a score to display. The markers are not reimplemented here."""
	s, e = now
	b, be = base
	d = s / b
	rel = ((e / s) ** 2 + (be / b) ** 2) ** 0.5 if (e and be) else None
	if rel is not None and d * (1 - rel) <= 1.0 <= d * (1 + rel):
		return f"{d:.2f}× {STRADDLE}"
	flag = f" {SOFT}{100 * e / s:.0f}%" if e and s and e / s >= ERR_MARK else ""
	return f"{d:.2f}×" + flag + (f" {NOISE}" if abs(d - 1.0) < NOISE_BAND else "")



def header(order: list[str]) -> str:
	# One column list feeds both rows, so the separator can never drift from the header - it had an
	# extra `---` when the delta columns were counted separately, which made the whole table render as text.
	cols = ["cell", "params"] + order
	return "| " + " | ".join(cols) + " |\n| " + " | ".join(["---", "---"] + ["---:" for _ in cols[2:]]) + " |"


def main(argv: list[str]) -> int:
	# The markers are non-ASCII, and a Windows console defaults to cp1252, which raises UnicodeEncodeError
	# on them rather than degrading to a question mark. GitHub runners are UTF-8; this is for local runs.
	if hasattr(sys.stdout, "reconfigure"):
		sys.stdout.reconfigure(encoding="utf-8")
	ref = None
	base_dir = None
	tag = None
	files = []
	i = 0
	while i < len(argv):
		if argv[i] == "-ref":
			ref = argv[i + 1]
			i += 2
		elif argv[i] == "-base":
			base_dir = Path(argv[i + 1])
			i += 2
		elif argv[i] == "-tag":
			tag = argv[i + 1]
			i += 2
		else:
			files.append(Path(argv[i]))
			i += 1

	if not files:
		print("usage: ci/perf-matrix.py [-ref <label>] capture.json ...", file=sys.stderr)
		print("usage: ci/perf-matrix.py [-ref <label>] [-base <dir>] [-tag <tag>] capture.json ...", file=sys.stderr)

	legs = {}
	shapes: dict[str, str | None] = {}
	said: dict[str, Path] = {}
	for f in files:
		leg = label(f)
		per = {}
		for b, key, score, err in rows(f):
			per[(b, key)] = (score, err)
		# A leg label is arch+variant/jdk/gate, so two captures that collide on it are indistinguishable in
		# the column header. Silently keeping the last one turns an A/B into a capture compared against
		# itself, which is not a test that fails loudly - it is a table of 1.00x ratios that reads as a flat
		# result. Two rounds of one gate belong in two directories, as the band pair does.
		if leg in legs:
			print(f"two captures share the leg label {leg}:", file=sys.stderr)
			print(f"  {said[leg]}", file=sys.stderr)
			print(f"  {f}", file=sys.stderr)
			print("one would overwrite the other, so this is not a comparison", file=sys.stderr)
			return 1
		said[leg] = f
		if per:
			legs[leg] = per
			shapes[leg] = leg_knobs(f)

	# A knob round and the shipped shape are two different code paths, so one table holding both is not
	# a comparison - it is a knob measured against the wrong build, which is exactly the trap the
	# followups spec's measurement protocol names. gate.sh takes one KNOBS per run, so a disagreement
	# here means two rounds were globbed into one leg dir, which is what test-output/legs quietly
	# accumulates. Refuse rather than print a table nobody should read.
	seen = sorted({s for s in shapes.values() if s is not None})
	# Two shapes are only a trap when the table also diffs against a committed baseline: `vs baseline` is a
	# leg against its own previous round, so a knob leg measured against a shipped-shape baseline prints a
	# ratio that looks like a finding and isn't one. With no baseline in play, a control/knob pair on one
	# host is precisely the comparison item 1 needs, so that is allowed and labelled below.
	if len(seen) > 1 and base_dir:

		print("captures carry more than one code shape, so this table is not a comparison:", file=sys.stderr)
		for leg, s in sorted(shapes.items()):
			print(f"  {leg}: {s if s is not None else 'unknown (no # knobs= header)'}", file=sys.stderr)
		return 1


	# A committed baseline is one capture per leg, named `<arch>-<jdk>-<gate>.json`, and the directory it lives
	# in names the tier. Only a ratio of two runs of the same cells on the same host cancels that host's
	# systematic error, so this compares a leg against its own previous round, never against another leg.
	bases: dict[str, dict] = {}
	weak_bases: list[str] = []
	if base_dir:
		for f in sorted(base_dir.glob("*.json")):
			per = {}
			missing = 0
			for b, key, score, err in rows(f):
				per[(b, key)] = (score, err)
				# A baseline with no error bar is strictly weaker than one adopted with it: a ratio
				# against it can never say whether it straddles 1.0, so say so rather than printing a
				# bare number that looks decision-grade.
				if err is None or err != err:
					missing += 1
			if per:
				bases[base_label(f.stem)] = per
				if missing:
					weak_bases.append(f"{f.name} ({missing}/{len(per)})")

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
	loop_cells = {"appendLoop", "appendPresized"}

	# The tag is how a round is identified once it is done, so it goes in the heading rather than in the filenames:
	# the artifact paths and the compare job's `ci-*.json` glob depend on those staying `ci-<gate>`.
	print(f"## perf matrix{' — ' + tag if tag else ''}")
	print()
	print(f"{len(legs)} legs across {len(gates)} gate{'s' if len(gates) > 1 else ''}. Scores are **indicative**, not "
		"decision-grade: a GitHub runner moves 10-20% between runs, so read the ratios as direction, not as a threshold.")
	print(LEGEND)
	known_shape = seen[0] if len(seen) == 1 else None
	if known_shape and known_shape != "<none>":
		print(f"Knobs: `{known_shape}` - every leg in this table ran that shape, not the shipped code.")
	elif len(seen) > 1:
		print("Knobs: the legs in this table carry different code shapes, so this is a knob A/B on one host "
			"against `-ref`, not a round against a baseline:")
		for leg, s in sorted(shapes.items()):
			if s is not None:
				print(f"  {leg}: {s}")
	if any(s is None for s in shapes.values()):
		print("One or more captures state no knobs, so their code shape is unknown from the table alone.")

	if bases:
		print(f"Baselines: {base_dir} ({len(bases)} legs) - the `vs baseline` table below compares each leg with")
		print("its own committed capture, which is the only comparison that cancels a host's systematic error.")
		if weak_bases:
			print(f"{len(weak_bases)} baseline file(s) carry no scoreError: {', '.join(weak_bases)}. Those")
			print("`vs baseline` ratios cannot show `≶`, so they read as bare numbers - re-adopt them with")
			print("ci/adopt-baseline.sh, don't hand-edit.")
	elif base_dir:
		print(f"No committed baseline in {base_dir} - every `vs baseline` cell below will be empty.")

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
			# The whole (score, error) tuple travels into mark(), not just the score - the error bar is
			# what decides whether a ratio is a finding or a straddle.
			cells_txt = [mark(legs[leg].get((b, key)), None if i == 0 else legs[group[0]].get((b, key)))
				for i, leg in enumerate(group)]
			print(f"| `{b.split('.')[-1]}` | `{short(key)}` | {' | '.join(cells_txt)} |")

		if bases:
			print()
			print("#### vs baseline")
			print()
			print("Each leg against its own committed capture on the same arch and JDK, per tier. A ratio here is the")
			print("round-over-round move; a blank means that leg has no committed baseline yet.")
			print()
			print(header(names))
			for b, key in cells:
				row = []
				for leg in group:
					now = legs[leg].get((b, key))
					bl = bases.get(leg, {}).get((b, key))
					if now is None or now[0] is None or bl is None or not bl[0]:
						row.append("-")
						continue
					row.append(ratio_mark(now, bl))
				print(f"| `{b.split('.')[-1]}` | `{short(key)}` | {' | '.join(row)} |")
		if any(b.split(".")[-1] in loop_cells for b, _ in cells):
			print()
			print("#### per element (score / size)")
			print()
			print("`appendLoop` and `appendPresized` both score the whole build, so this is the only way to read")
			print("a per-append cost out of them. `appendPresized` builds into an array sized to the final length,")
			print("so it pays no growth copies: the gap between the two rows is reallocation, not append. That is")
			print("the split a `DEFAULT_CAP` decision needs, and `appendLoop` alone cannot give it.")
			print()
			print(header(names))
			for b, key in cells:
				if b.split(".")[-1] not in loop_cells:
					continue
				n = int(key.split("size=")[1].split(",")[0]) if "size=" in key else 0
				if not n:
					continue
				per = []
				for pair in [legs[leg].get((b, key)) for leg in group]:
					if pair is None or pair[0] is None:
						per.append(None)
						continue
					# Dividing both score and error by n leaves the relative error alone, so a per-element
					# cell can still say whether it is soft or whether its ratio straddles.
					per.append((pair[0] / n, pair[1] / n if pair[1] is not None else None))
				base = per[0]
				cells_txt = [mark(v, None if i == 0 else base) for i, v in enumerate(per)]
				print(f"| `{b.split('.')[-1]}` | `{short(key)}` | {' | '.join(cells_txt)} |")

	return 0


if __name__ == "__main__":
	sys.exit(main(sys.argv[1:]))
