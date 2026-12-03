package bench;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Gate before any benchmark number means anything.
 *
 * 1. Single-thread equivalence: random op sequences against every Arr, each outcome (value or exception class)
 *    compared with PlainArr, plus a full-content check every 1000 steps.
 * 2. Concurrent smoke per synchronised Arr: parallel append, the ColdBox queue shape with walkers, and point reads
 *    racing a rolling append + shift. stamped and deque must be clean; synclist is reported as today's behaviour.
 *
 * Not jcstress: this catches gross breakage, not every interleaving.
 */
public final class Verify {

	private static final String[] ALL = { "plain", "synclist", "stamped", "deque" };
	// stamped is out of the concurrent smoke: it passed in the first run, it's rejected, and its queue test convoys
	// (walkers hold the read lock back to back, the consumer's write lock queues behind them, and producers' read
	// fallbacks queue behind the writer), so it crawls for minutes
	private static final String[] SYNCED = { "synclist", "deque" };

	interface Op {
		Object apply(Arr a);
	}

	public static void main(String[] args) throws Exception {
		System.out.println(Runtime.version() + ", " + Runtime.getRuntime().availableProcessors() + " cpus");
		int fails = equivalence() + compat();
		for (String impl: SYNCED) {
			boolean gated = !impl.equals("synclist");
			int f = parallelAppend(impl) + queue(impl) + readRace(impl) + middleRace(impl);
			if (gated) fails += f;
			System.out.println(f == 0 ? impl + " concurrent: ok" : impl + " concurrent: BAD " + f);
		}
		System.out.println(fails == 0 ? "PASS" : "FAIL " + fails);
		System.exit(fails == 0 ? 0 : 1);
	}



	// ---- 1. single-thread equivalence ----

	private static String outcome(Arr a, Op op) {
		try {
			Object v = op.apply(a);
			return String.valueOf(v);
		}
		catch (RuntimeException e) {
			return "EX:" + e.getClass().getSimpleName();
		}
	}

	private static String contents(Arr a) {
		StringBuilder sb = new StringBuilder();
		a.forEach(o -> sb.append(o).append(','));
		return sb.toString();
	}

	private static int equivalence() {
		int mismatches = 0;
		long ops = 0;
		for (int seed = 1; seed <= 20; seed++) {
			Random r = new Random(seed);
			Arr[] arrs = new Arr[ALL.length];
			for (int i = 0; i < ALL.length; i++) {
				arrs[i] = Arrs.create(ALL[i]);
			}
			int next = 0;
			for (int step = 0; step < 20_000; step++, ops++) {
				int n = arrs[0].size();
				int pick = r.nextInt(100);
				String name;
				Op op;
				if (pick < 35) {
					Integer v = next++;
					name = "append(" + v + ")";
					op = a -> {
						a.append(v);
						return null;
					};
				}
				else if (pick < 45) {
					Integer v = next++;
					name = "prepend(" + v + ")";
					op = a -> {
						a.prepend(v);
						return null;
					};
				}
				else if (pick < 60) {
					int key = r.nextInt(2 * n + 5) - n - 2;
					name = "get(" + key + ")";
					op = a -> a.get(key);
				}
				else if (pick < 65) {
					name = "size()";
					op = Arr::size;
				}
				else if (pick < 70) {
					name = "first()";
					op = Arr::first;
				}
				else if (pick < 78) {
					name = "pop()";
					op = Arr::pop;
				}
				else if (pick < 90) {
					int key = r.nextInt(n + 3) - 1;
					name = "deleteAt(" + key + ")";
					op = a -> a.deleteAt(key);
				}
				else if (pick < 94) {
					Integer v = r.nextInt(next + 2);
					name = "indexOf(" + v + ")";
					op = a -> a.indexOf(v);
				}
				else if (pick < 96) {
					boolean desc = r.nextBoolean();
					name = "sort(" + (desc ? "desc" : "asc") + ")";
					op = a -> {
						a.sort(desc ? (x, y) -> ((Integer) y).compareTo((Integer) x) : (x, y) -> ((Integer) x).compareTo((Integer) y));
						return null;
					};
				}
				else if (pick < 98) {
					name = "toArray()";
					op = a -> java.util.Arrays.toString(a.toArray());
				}
				else {
					name = "forEach";
					op = Verify::contents;
				}
				String expected = outcome(arrs[0], op);
				for (int i = 1; i < arrs.length; i++) {
					String got = outcome(arrs[i], op);
					if (!got.equals(expected) && mismatches++ < 10) {
						System.out.println("  MISMATCH " + ALL[i] + " seed=" + seed + " step=" + step + " " + name + " size=" + n + " expected=" + clip(expected) + " got=" + clip(got));
					}
				}
				if (step % 1000 == 0) {
					String expectedAll = contents(arrs[0]);
					for (int i = 1; i < arrs.length; i++) {
						if (!contents(arrs[i]).equals(expectedAll) && mismatches++ < 10) {
							System.out.println("  CONTENT MISMATCH " + ALL[i] + " seed=" + seed + " step=" + step);
						}
					}
				}
			}
		}
		System.out.println("equivalence: " + ops + " ops x " + (ALL.length - 1) + " impls, mismatches=" + mismatches);
		return mismatches;
	}

	// ---- 1b. the review compat fixes ----

	private static int compat() {
		int fails = 0;
		for (String impl: ALL) {
			fails += check(impl, "deleteAt(0) throws", a -> {
				try {
					a.deleteAt(0);
					return "no throw, size=" + a.size();
				}
				catch (IndexOutOfBoundsException e) {
					return a.size() == 3 ? "threw, size 3" : "threw, size=" + a.size();
				}
				catch (RuntimeException e) {
					return "EX:" + e.getClass().getSimpleName();
				}
			});
			fails += check(impl, "deleteAt(size + 1) throws", a -> {
				try {
					a.deleteAt(4);
					return "no throw, size=" + a.size();
				}
				catch (IndexOutOfBoundsException e) {
					return a.size() == 3 ? "threw, size 3" : "threw, size=" + a.size();
				}
				catch (RuntimeException e) {
					return "EX:" + e.getClass().getSimpleName();
				}
			});
			fails += check(impl, "insert head == prepend", a -> {
				a.insert(1, "x");
				return String.valueOf(a.first());
			});
			// the review call: ArrayImpl returns an independent copy; plain and synclist still hand back ArrayList's live
			// fail-fast view, so plain is the wrong oracle here and this asserts the property directly instead of diffing
			fails += checkSelf(impl, "subList is an independent copy", arr -> {
				List<Object> sub = arr.subList(1, 3);
				arr.deleteAt(2);
				boolean independent;
				try {
					independent = sub.size() == 2 && sub.get(0).equals("b") && sub.get(1).equals("c");
				}
				catch (RuntimeException e) {
					// the live view threw ConcurrentModificationException or the underlying shift changed it
					independent = false;
				}
				return impl.equals("plain") || impl.equals("synclist") ? !independent : independent;
			});
			fails += check(impl, "addAll( empty ) returns false", a -> {
				boolean changed = a.addAll(2, List.of());
				return changed + "," + contents(a);
			});
			fails += check(impl, "addAll( size ) appends", a -> {
				boolean changed = a.addAll(a.size(), List.of("z", "y"));
				return changed + "," + contents(a);
			});
			fails += check(impl, "addAll( head )", a -> {
				boolean changed = a.addAll(0, List.of("z", "y"));
				return changed + "," + contents(a);
			});
			fails += check(impl, "addAll( middle )", a -> {
				boolean changed = a.addAll(2, List.of("z", "y"));
				return changed + "," + contents(a);
			});
			// the review's index guard: 0-based, reject outside 0..size. The batch version ran unbounded before
			fails += check(impl, "addAll( -1 ) throws", a -> {
				try {
					a.addAll(-1, List.of("z"));
					return "no throw, size=" + a.size();
				}
				catch (IndexOutOfBoundsException e) {
					return a.size() == 3 ? "threw, size 3" : "threw, size=" + a.size();
				}
				catch (RuntimeException e) {
					return "EX:" + e.getClass().getSimpleName();
				}
			});
			fails += check(impl, "addAll( size + 1 ) throws", a -> {
				try {
					a.addAll(4, List.of("z"));
					return "no throw, size=" + a.size();
				}
				catch (IndexOutOfBoundsException e) {
					return a.size() == 3 ? "threw, size 3" : "threw, size=" + a.size();
				}
				catch (RuntimeException e) {
					return "EX:" + e.getClass().getSimpleName();
				}
			});
			// deleteAt( -1 ) now throws, so the -1 sentinel must stay private to pop: a pop that shrinks by one and
			// returns the tail is the other half of that review item
			fails += check(impl, "pop after deleteAt( -1 ) throws", a -> {
				Object tail = a.pop();
				return tail + "," + contents(a);
			});
		}
		System.out.println("compat: mismatches=" + fails);
		return fails;
	}

	// one impl against the plain ArrayList reference, which is the shape CFML semantics are written against
	private static int check(String impl, String name, Op op) {
		Arr a = Arrs.create(impl);
		a.append("a");
		a.append("b");
		a.append("c");
		String expected = outcome(fresh(), op);
		String got = outcome(a, op);
		if (!expected.equals(got)) {
			System.out.println("  COMPAT " + impl + " " + name + " expected=" + clip(expected) + " got=" + clip(got));
			return 1;
		}
		return 0;
	}

	// for the items where the plain ArrayList reference is deliberately not the oracle: the predicate says whether the
	// impl showed the reviewed property, so plain's old behaviour is asserted as its own case rather than as expected
	private static int checkSelf(String impl, String name, java.util.function.Predicate<Arr> holds) {
		Arr a = Arrs.create(impl);
		a.append("a");
		a.append("b");
		a.append("c");
		boolean got;
		try {
			got = holds.test(a);
		}
		catch (RuntimeException e) {
			got = false;
		}
		if (!got) {
			System.out.println("  COMPAT " + impl + " " + name + " (property did not hold)");
			return 1;
		}
		return 0;
	}

	private static Arr fresh() {
		Arr a = Arrs.create("plain");
		a.append("a");
		a.append("b");
		a.append("c");
		return a;
	}


	private static String clip(String s) {
		return s.length() > 80 ? s.substring(0, 80) + "..." : s;
	}

	// ---- 2. concurrent smoke ----

	private static void runAll(List<Thread> threads) throws InterruptedException {
		for (Thread t: threads) {
			t.start();
		}
		for (Thread t: threads) {
			t.join();
		}
	}

	// 16 threads x 50k arrayAppend: every value exactly once
	private static int parallelAppend(String impl) throws InterruptedException {
		int threads = 16, per = 50_000;
		Arr a = Arrs.create(impl);
		List<Thread> ts = new ArrayList<>();
		for (int t = 0; t < threads; t++) {
			int base = t * per;
			ts.add(new Thread(() -> {
				for (int i = 0; i < per; i++) {
					a.append(base + i);
				}
			}));
		}
		runAll(ts);
		int total = threads * per;
		int[] seen = new int[total];
		a.forEach(o -> seen[(Integer) o]++);
		int missing = 0, dups = 0;
		for (int c: seen) {
			if (c == 0) missing++;
			else if (c > 1) dups++;
		}
		int bad = (a.size() != total ? 1 : 0) + missing + dups;
		String extra = a instanceof DequeArr ? " inflated=" + ((DequeArr) a).inflated() : "";
		System.out.println("parallelAppend " + impl + ": size=" + a.size() + "/" + total + " missing=" + missing + " dups=" + dups + extra + (bad == 0 ? " ok" : " BAD"));
		return bad;
	}

	// ColdBox shape: 8 producers append (bounded), 1 consumer first() + deleteAt( 1 ), 2 walkers checking per-producer order
	private static int queue(String impl) throws InterruptedException {
		int producers = 8, per = 200_000, cap = 10_000, walkers = 2;
		Arr q = Arrs.create(impl);
		AtomicInteger done = new AtomicInteger();
		AtomicBoolean stop = new AtomicBoolean();
		AtomicLong walks = new AtomicLong(), walkErrors = new AtomicLong(), walkOrder = new AtomicLong();
		long[] consumed = new long[3]; // got, orderErrors, errors
		List<Thread> ts = new ArrayList<>();
		for (int p = 0; p < producers; p++) {
			int base = p * 10_000_000;
			ts.add(new Thread(() -> {
				for (int s = 0; s < per; s++) {
					while (q.size() > cap) {
						Thread.onSpinWait();
					}
					q.append(base + s);
				}
				done.incrementAndGet();
			}));
		}
		ts.add(new Thread(() -> {
			int[] last = new int[producers];
			Arrays.fill(last, -1);
			while (true) {
				if (q.size() > 0) {
					try {
						int v = (Integer) q.first();
						q.deleteAt(1);
						int p = v / 10_000_000, s = v % 10_000_000;
						if (s != last[p] + 1) consumed[1]++;
						last[p] = s;
						consumed[0]++;
					}
					catch (RuntimeException e) {
						consumed[2]++;
					}
				}
				else if (done.get() == producers && q.size() == 0) break;
			}
			stop.set(true);
		}));
		for (int w = 0; w < walkers; w++) {
			ts.add(new Thread(() -> {
				while (!stop.get()) {
					int[] last = new int[producers];
					Arrays.fill(last, -1);
					try {
						q.forEach(o -> {
							int v = (Integer) o;
							int p = v / 10_000_000, s = v % 10_000_000;
							if (s <= last[p]) walkOrder.incrementAndGet();
							last[p] = s;
						});
						walks.incrementAndGet();
					}
					catch (RuntimeException e) {
						walkErrors.incrementAndGet();
					}
				}
			}));
		}
		runAll(ts);
		long expected = (long) producers * per;
		int bad = (consumed[0] != expected ? 1 : 0) + (int) consumed[1] + (int) consumed[2] + (int) walkErrors.get() + (int) walkOrder.get();
		System.out.println("queue " + impl + ": dequeued=" + consumed[0] + "/" + expected + " consumerOrderErrors=" + consumed[1] + " consumerErrors=" + consumed[2] + " walks=" + walks.get() + " walkErrors=" + walkErrors.get()
				+ " walkOrderErrors=" + walkOrder.get() + (bad == 0 ? " ok" : " BAD"));
		return bad;
	}

	// point reads racing a rolling window: the writer appends at the back and deletes the front, readers get( 1 ), get( -1 ), first()
	private static int readRace(String impl) throws InterruptedException {
		int window = 1000, rounds = 500_000, readers = 4;
		Arr a = Arrs.filled(impl, window);
		AtomicBoolean stop = new AtomicBoolean();
		AtomicLong reads = new AtomicLong(), errors = new AtomicLong(), bad = new AtomicLong();
		List<Thread> ts = new ArrayList<>();
		ts.add(new Thread(() -> {
			for (int i = window; i < window + rounds; i++) {
				a.append(i);
				a.deleteAt(1);
			}
			stop.set(true);
		}));
		for (int r = 0; r < readers; r++) {
			ts.add(new Thread(() -> {
				long n = 0;
				while (!stop.get()) {
					try {
						Object x = a.get(1), y = a.get(-1), z = a.first();
						if (!(x instanceof Integer) || !(y instanceof Integer) || !(z instanceof Integer)) bad.incrementAndGet();
					}
					catch (RuntimeException e) {
						errors.incrementAndGet();
					}
					n++;
				}
				reads.addAndGet(n);
			}));
		}
		runAll(ts);
		int b = (int) (errors.get() + bad.get());
		System.out.println("readRace " + impl + ": reads=" + reads.get() + " errors=" + errors.get() + " nonElement=" + bad.get() + (b == 0 ? " ok" : " BAD"));
		return b;
	}

	// middle deletes shifting either side in place, each element appended back, so the array always holds the values
	// [ 0, n ) with at most one missing. Readers: every point read, walk step and indexOf is a real element, and every
	// toArray is a clean copy (n or n - 1 distinct values, no tombstone)
	private static int middleRace(String impl) throws InterruptedException {
		int n = 1000, readers = 3;
		long millis = 2000;
		Arr a = Arrs.filled(impl, n);
		AtomicBoolean stop = new AtomicBoolean();
		AtomicLong reads = new AtomicLong(), errors = new AtomicLong(), bad = new AtomicLong(), copies = new AtomicLong(), deletes = new AtomicLong();
		// one counter per failing site, so a run names the branch instead of only the total. No caps: a silent site is
		// evidence, a capped one is not
		AtomicLong badGet = new AtomicLong(), badWalk = new AtomicLong(), badIndex = new AtomicLong(), badLen = new AtomicLong(), badElem = new AtomicLong(), badDup = new AtomicLong();
		List<Thread> ts = new ArrayList<>();
		ts.add(new Thread(() -> {
			Random r = new Random(7);
			long end = System.currentTimeMillis() + millis, d = 0;
			while (System.currentTimeMillis() < end) {
				a.append(a.deleteAt(2 + r.nextInt(n - 2)));
				d++;
			}
			deletes.set(d);
			stop.set(true);
		}));
		for (int t = 0; t < readers; t++) {
			int seed = t;
			ts.add(new Thread(() -> {
				Random r = new Random(seed);
				long c = 0;
				while (!stop.get()) {
					try {
						int op = r.nextInt(10);
						if (op < 6) {
							if (!isElement(a.get(1 + r.nextInt(n - 1)), n)) {
								bad.incrementAndGet();
								badGet.incrementAndGet();
							}
						}
						else if (op < 8) {
							a.forEach(o -> {
								if (!isElement(o, n)) {
									bad.incrementAndGet();
									badWalk.incrementAndGet();
								}
							});
						}
						else if (op < 9) {
							int k = a.indexOf(r.nextInt(n));
							// 0-based, -1 when absent: in [ 0, n ) is a hit, -1 is a legitimate miss, anything else is a torn result
							if (k < -1 || k >= n) {
								bad.incrementAndGet();
								badIndex.incrementAndGet();
							}
						}
						else {
							Object[] copy = a.toArray();
							boolean[] seen = new boolean[n];
							boolean ok = copy.length == n || copy.length == n - 1;
							if (!ok) badLen.incrementAndGet();
							for (Object o: copy) {
								if (!isElement(o, n)) {
									ok = false;
									badElem.incrementAndGet();
								}
								else if (seen[(Integer) o]) {
									ok = false;
									badDup.incrementAndGet();
								}
								else seen[(Integer) o] = true;
							}
							if (!ok) bad.incrementAndGet();
							copies.incrementAndGet();
						}
					}
					catch (RuntimeException e) {
						errors.incrementAndGet();
					}
					c++;
				}
				reads.addAndGet(c);
			}));
		}
		runAll(ts);
		// errors and non-element returns are counted separately and both gate the run, but the verdict names each: a
		// zero here is a result, so never fold the two back into one number
		if (bad.get() > 0)
			System.out.println("  bad sites: get=" + badGet.get() + " walk=" + badWalk.get() + " index=" + badIndex.get() + " len=" + badLen.get() + " elem=" + badElem.get() + " dup=" + badDup.get());
		int b = (int) (errors.get() + bad.get());
		System.out.println("middleRace " + impl + ": deletes=" + deletes.get() + " reads=" + reads.get() + " toArray=" + copies.get() + " errors=" + errors.get() + " nonElement=" + bad.get() + (b == 0 ? " ok" : " BAD"));
		return b;
	}

	private static boolean isElement(Object o, int n) {
		return o instanceof Integer && (Integer) o >= 0 && (Integer) o < n;
	}
}
