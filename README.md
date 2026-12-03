# deque-arm-jcstress

Throwaway repo: runs the [jcstress](https://github.com/openjdk/jcstress) slot-reuse and middle-shift tests for a lock-free-read deque (`src/main/java/bench/DequeArr.java`, the model behind Lucee's [LDEV-6811](https://luceeserver.atlassian.net/browse/LDEV-6811) `ArrayImpl` port) on GitHub's arm64 and x86 runners.

The question: `fill()` (resize, or a set past the end) bumps the epoch with a release store, then writes the reused slots with plain stores. A release only orders the stores before it, so on a weakly ordered CPU a reader holding stale bounds could see the new slot value without the new epoch. The fix is a `storeStoreFence` after the bump.

- `fenced`: the fix, the default.
- `nofence`: `-Ddeque.fillnofence=true`, the code as first ported.
- `novalidate`: `-Ddeque.novalidate=true`, readers skip the epoch check. Not a fix — the control that proves the tests can observe a torn read at all.

## Running

```sh
./verify.bat                 # builds both modules, then single-thread equivalence + compat + concurrent smoke
bash ci/jcstress.sh quick 1 results/local          # the CI leg locally, cheap: direction only
bash ci/jcstress.sh stress 2 results/local         # what CI runs; ~the full cost
bash ci/jcstress.sh stress 2 results/nofence '-Ddeque.fillnofence=true'   # the negative control
```

`ci/jcstress.sh <mode> <repeat> <results-dir> [knobs]` is the same script CI calls, so a local run and a
runner run report identically. It writes `jcstress.txt` and `summary.txt` beside each other and **fails
loudly** on two things a green exit code does not catch: an arm that never ran, and a forbidden outcome.

The filter selects 8 of the 21 `DequeStress` classes. Which 8, and why the other 13 are out, is written
into the script next to the filter — an omission with a reason is not the same as one nobody noticed.

## Which tests mean what

`ReuseFillSet` and `ReuseFillResize` are the cells the fence exists for: `fill()` racing a reader over a
reused slot. `MiddleInsert*` and `Middle*ShiftVsToArray` cover the write paths the port added
(`insert`, `set`, `resize`) and the bulk read (`range()`) under a middle shift. The remaining `Reuse*`
tests cover append / prepend reuse and pass with or without the fence.

A clean run proves only what executed. Without the fence, arm64 failed in 61 of 146 configs and x86 never
failed at all — which is what a `LoadLoad` hole on a sequentially consistent architecture predicts, and
why the x86 leg is a control rather than a second opinion.
