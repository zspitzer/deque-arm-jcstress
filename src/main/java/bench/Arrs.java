package bench;

import java.util.function.Consumer;

final class Arrs {

	private Arrs() {}

	static Arr create(String impl) {
		return create(impl, 0);
	}

	// cap = 0 is the no-arg shape. A real cap is the exact-size shape: the caller already knows how many
	// elements it will hold, so the build should pay no growth copies at all.
	static Arr create(String impl, int cap) {
		switch (impl) {
			case "plain":
				return cap == 0 ? new PlainArr() : new PlainArr(cap);
			case "synclist":
				return cap == 0 ? new SyncListArr() : new SyncListArr(cap);
			case "stamped":
				return cap == 0 ? new StampedArr() : new StampedArr(cap);
			case "deque":
				// cap == 0 keeps core's eager DEFAULT_CAP; a given cap is the size a literal or a known-size
				// caller would ask for.
				return cap == 0 ? new DequeArr( DequeArr.DEFAULT_CAP, sync() ) : new DequeArr( cap, sync() );
			default:
				throw new IllegalArgumentException("unknown impl [" + impl + "]");
		}
	}

	static Object[] values(int n) {
		Object[] v = new Object[n];
		for (int i = 0; i < n; i++) {
			v[i] = Integer.valueOf(i);
		}
		return v;
	}

	static Arr filled(String impl, int n) {
		Arr a = create(impl);
		for (Object v: values(n)) {
			a.append(v);
		}
		return a;
	}

	// Sync is a property of the deque only: `plain` and `synclist` have no unsynchronized shape, so the two
	// references ignore the flag and a !sync round compares deque to the same reference on both sides. The
	// thread-local lives here rather than being threaded through every cell, because a JMH @Setup that builds the
	// array is the only place that needs it, and adding a parameter to filled() would touch every caller for one user.
	private static final ThreadLocal<Boolean> SYNC = ThreadLocal.withInitial(() -> Boolean.TRUE);

	static void sync(boolean b) {
		SYNC.set(b);
	}

	private static boolean sync() {
		return SYNC.get();
	}

	// a for-in body: sums the elements, so the walk can't be dead-code eliminated
	static final class Sum implements Consumer<Object> {
		int acc;

		@Override
		public void accept(Object o) {
			acc += (Integer) o;
		}
	}
}
