# Conventions

Repo-local. Everything here is decided once, in one place, and the code points at the file and line
that owns it rather than restating the rule.

## Number display

One renderer: `ci/perf-matrix.py`. Four helpers, and no formatting lives anywhere else in this repo
— no awk for number formatting (the two awk uses in `ci/gate.sh` and `ci/jvmprobe.sh` extract JVM
flags for the banner), and `ci/gate.sh` and `ci/jcstress.sh` print raw transcripts, not summaries.

| helper | owns | find it with |
| --- | --- | --- |
| `short(key)` | param display — `size=100000` → `size=100k` | `rg -n 'def short' ci/perf-matrix.py` |
| `score(value)` | ns score precision and `k`/`M` abbreviation | `rg -n 'def score' ci/perf-matrix.py` |
| `mark(value, base)` | the score cell, the ratio, and every marker | `rg -n 'def mark' ci/perf-matrix.py` |
| `ratio_mark(now, base)` | the `vs baseline` cell: the same arithmetic as `mark()`, no score to show | `rg -n 'def ratio_mark' ci/perf-matrix.py` |

### Precision

Three significant figures, because a digit only carries information while it is holding one, and a
GitHub runner moves 10-20% between rounds. Below 1M this gives `2.90`, `22.3`, `206k`.

The exception is deliberate: at the `M` end the rule becomes fixed three decimals, not sig-figs, so
`1.330M` and `1.310M` stay distinguishable. The whole-build cells are exactly where the arm64/x86 gap
is worth reading, and sig-figs would round both to `1.33M` and throw away the only reliable part of
the row — the ratio between legs. Magnitude is a bad proxy for precision; see `#error-bars` below.

### Markers

Defined once as `SOFT` / `NOISE` / `STRADDLE` in `ci/perf-matrix.py`, next to the two thresholds they
test against (`ERR_MARK` and `NOISE_BAND`), and printed in a
`LEGEND` line at the top of every matrix so they are never unexplained.

| marker | means |
| --- | --- |
| `±N%` | JMH's own error bar is ≥ `ERR_MARK` (5%) of the score — the measurement itself is soft |
| `≈` | the ratio is inside the runner's `NOISE_BAND` (10%) round-to-round noise band |
| `≶` | the two error bars propagated in quadrature straddle 1.0, so the direction is unknown |

These are three different uncertainties and must stay separate: `±` is JMH's confidence interval
*within* a capture, `≈` is host drift *between* rounds, `≶` is the arithmetic on both.

Stdout is forced to UTF-8 (`sys.stdout.reconfigure`) because a Windows console defaults to cp1252 and
raises `UnicodeEncodeError` on the markers instead of degrading.

### Error bars

`scoreError` is read by `rows()` and must be carried everywhere it is used: `adopt-baseline.sh` keeps it
in the trimmed baseline (the `"scoreError"` key), and `mark()` needs
it on both sides of a ratio. A baseline adopted before that rule can print a ratio but can never
print `≶`, so it is strictly weaker than one adopted after — re-adopt, don't hand-edit.

Measured on round `47091250258`, gate tier: 287 of 432 cells have an error bar under 1%, and the
worst are the whole-build cells — `appendLoop` at `n=100000` is 3.66M ±1.33M (36%). So the biggest
numbers in the table are the least trustworthy ones, which is the reason the marker exists.

## Where run artifacts go

| artifact | where | why |
| --- | --- | --- |
| JMH captures | `test-output/analysis/<TAG>.txt` and `.json`, named by `ci/gate.sh`'s `TAG` | gitignored; the round's identity is the run *title*, not the filename |
| perf baselines | committed `baselines/<tier>/<arch>-<jdk>-<gate>.json` | a runner is ephemeral and `actions/cache` has no retention guarantee; a cache miss would show up as a table full of `-` |
| jcstress report | `-r "$RESULTS/<i>"`, i.e. `results/` in CI | set by `ci/jcstress.sh` |
| jcstress `.bin.gz` archive | moved into `$RESULTS/<i>` after the run | jcstress writes it into its own CWD and `-r` does not move it; only what *this* iteration produced is moved, via a `mktemp` marker |
| `jcstress.txt` / `summary.txt` | CWD, deliberately | asserted on in place; a committed transcript is a stale claim about a run nobody can reproduce |

## Baseline adoption

`ci/adopt-baseline.sh <dir> <smoke|gate> [gate ...]` — copies a round's downloaded artifacts into
`baselines/<tier>/`, trimming to benchmark, params, score and scoreError (172K → a few KB per leg,
so a baseline stays diffable). Refuses to overwrite without `OVERWRITE=1` and skips any directory
that does not name an arch, JDK and gate.

The tier is part of the path, not the filename: a `gate` capture is not comparable to a `smoke` one.

## CI

`.github/workflows/perf.yml` and `.github/workflows/jcstress.yml` are the spec — read them, don't
re-read this section. Four rules that are not obvious from the YAML and break silently if you edit
either workflow:

- Both workflows have a `warm` job and it must stay byte-for-byte identical to the other, including
  the cache key. The key carries no os or JDK on purpose: one warm job, eight cold legs is the whole
  point.
- A leg is a *leg*, not a pass. `fail-fast: false` and `if: always()` mean a broken leg still ships
  whatever data it produced, and `compare` renders it against them.
- `tier` is a workflow input, not a matrix axis.
- The matrix table is uploaded as an artifact as well as appended to the step summary, because the
  summary dies with the run.

## Handing the rules to another testbed

Sharing is by *copy and cite*, not by import — `ci/gate.sh` and `ci/jcstress.sh` were lifted from
`keyvalue-holder-spike` that way, and a shared module would couple one repo's `ci/` to another's and
break the thing that makes those scripts portable. So a session on another testbed should implement
the same rules locally rather than reach for this file.

The files that encode them here:

- `ci/perf-matrix.py` — the only summary renderer in this repo: `short()`, `score()`, `mark()`, and the
  marker constants `SOFT` / `NOISE` / `STRADDLE`, alongside the thresholds they test against
  (`ERR_MARK`, `NOISE_BAND`) — that pairing is what the markers are, and it is what to copy.
- `ci/adopt-baseline.sh` — the trimmed record is keyed `"score"` and `"scoreError"`, and nothing else.
- `rows()` in `ci/perf-matrix.py` — the contract every capture reader must honour.

`keyvalue-holder-spike` has its own implementation and it does **not** match: `ci/matrix.awk` formats
with fixed `%.1f` and a trailing `*` when the error bar is ≥5% (`rg -n '"%.1f"' ci/matrix.awk`), and
`ci/thresholds.awk` is where its straddle rule lives. Same intent as the table above, different
output — `1330481.5*` against `1.330M`. If you are aligning the two, decide which is canonical first
and change the other one, not both at once, or a round from each folder stops being readable side by
side.
