package bench;

import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * indexOf: the bulk read that walks the whole array, and the one the read-path followups spec's item 1 is about. Every
 * DequeArr scan pays AA.getAcquire per element (DequeArr.scan), while range() and keys() use plain loads plus one
 * acquireFence, so the miss case is n barriers for nothing.
 *
 * The cells differ ONLY in where the target sits, so the loop shape is held constant and the answer is the walk length:
 * hitFirst is one step, miss is the whole array. hitMid and hitLast exist because a plain-load rewrite can regress the
 * short path while improving the long one, and the miss cell is the one item 1 predicts should move most.
 *
 * The target value is NOT an element for the miss cell - indexOf(-1) cannot hit, because Arrs fills with 0..n-1.
 *
 * Reads only: nothing mutates the array, so this is the uncontended cost every app pays, not a race. The concurrent
 * cells for scan() live in jcstress (DequeStress), not here.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(value = 1, jvmArgsAppend = { "-Xms2g", "-Xmx2g" })
@State(Scope.Thread)
public class ScanBench {

	@Param({ "plain", "synclist", "deque" })
	String impl;

	// the sweep is owned by ci/gate.sh (-p size=...), not by this annotation - these values are what `run.bat` uses
	// when no sweep is given. Keep them aligned with gate.sh or a run.bat capture is a third sweep nothing compares
	// to. They were { 5, 50, 1000 } and silently disagreed with every gate capture ever taken.
	@Param({ "10", "30", "100", "1000", "100000" })
	int size;

	// item 1 makes two separate claims and they need two separate rounds: `sync` is the plain-loads-plus-one-fence
	// shape, `!sync` is no fence at all (lock() returns immediately, so the array pays a barrier per element to
	// protect nobody). Only the deque has both shapes - Arrs ignores this for plain and synclist, so a !sync round
	// compares deque against the same two references as the sync round does.
	@Param({ "true", "false" })
	boolean sync;

	Arr arr;

	// the targets are stable per iteration, not per invoke, so the cell measures the scan and not a bounds computation
	Object first, mid, last, absent;

	@Setup(Level.Iteration)
	public void setup() {
		Arrs.sync(sync);
		arr = Arrs.filled(impl, size);
		first = arr.get(1);
		mid = arr.get(size / 2 + 1);
		last = arr.get(size);
		absent = Integer.valueOf(-1);
	}

	// the best case: the scan stops on the first element. If this moves, the loop prologue moved, not the walk
	@Benchmark
	public int hitFirst() {
		return arr.indexOf(first);
	}

	@Benchmark
	public int hitMid() {
		return arr.indexOf(mid);
	}

	@Benchmark
	public int hitLast() {
		return arr.indexOf(last);
	}

	// the full sweep, no hit: the cell item 1 is about. n elements, n acquire barriers on the current DequeArr.scan
	@Benchmark
	public int miss() {
		return arr.indexOf(absent);
	}
}
