package bench;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

import java.util.Comparator;
import java.util.ConcurrentModificationException;
import java.util.NoSuchElementException;

/**
 * {@code ArrayImpl} as merged on LDEV-6811, ported to plain Java: a deque with lock-free validated reads and a lazy
 * writer lock, in the same method order as core so the two can be read side by side.
 *
 * Readers never lock: load {@code h}, load {@code epoch} (retry while odd), load the packed {@code bounds}, acquire-load
 * the slot, re-read {@code epoch} and retry if it moved or the slot is the {@code TOMBSTONE}. Writes take one writer lock
 * per CFML operation, a thin CAS on {@code owner} inflated to a {@code ReentrantLock} only when a second writer contends,
 * and skipped entirely by an unsynchronized array. Removed end slots are tombstoned; a write into a reused slot or a
 * {@code set} bumps the epoch by 2, a middle shift runs inside an odd epoch with a {@code storeStoreFence} ahead of the
 * shift, and growth, {@code clear} and sort publish a new holder.
 *
 * Lucee plumbing is not modelled here: no {@code PageContext}, no {@code Duplicator}, no {@code streamList} /
 * {@code readObject}, no {@code Slice} or {@code LiveIterator}. {@code Arr} stands in for {@code ListAsArray}, and
 * {@code Arr.outOfRange()} / {@code Arr.empty()} for the {@code ExpressionException}s the BIFs throw.
 *
 * Anything this spike needs that core does not have sits in the {@code // SPIKE only} section at the end of the class.
 */
final class DequeArr implements Arr {

	static final int DEFAULT_CAP = 32;

	private static final Object TOMBSTONE = new Object();
	// read() result for a key outside the bounds
	private static final Object END = new Object();
	private static final Object[] EMPTY = {};
	// scan() result when it hit a tombstone
	private static final int DIRTY = -2;
	private static final int BULK_TRIES = 4;
	private static final int SPINS = 64;
	private static final int FIRST_GROWTH = 10;

	private static final class Holder {
		final Object[] data;
		// head in the high 32 bits, end in the low 32, so a reader gets a consistent pair from one load
		volatile long bounds;
		// even when stable, odd while a multi-slot shift is in progress; +2 before a write into a reused slot
		volatile int epoch;

		Holder(Object[] data, int head, int end) {
			this.data = data;
			this.bounds = pack(head, end);
		}
	}

	private static final VarHandle AA = MethodHandles.arrayElementVarHandle(Object[].class);
	private static final VarHandle BOUNDS;
	private static final VarHandle EPOCH;
	private static final VarHandle OWNER;
	private static final VarHandle LOCK;

	static {
		try {
			MethodHandles.Lookup l = MethodHandles.lookup();
			BOUNDS = l.findVarHandle(Holder.class, "bounds", long.class);
			EPOCH = l.findVarHandle(Holder.class, "epoch", int.class);
			OWNER = l.findVarHandle(DequeArr.class, "owner", Thread.class);
			LOCK = l.findVarHandle(DequeArr.class, "lock", ReentrantLock.class);
		}
		catch (ReflectiveOperationException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	private volatile Holder h;
	// lazy writer lock: a thin CAS on owner, inflated to a ReentrantLock the first time a second writer contends
	private volatile Thread owner;
	private int holds;
	private boolean viaLock;
	private volatile ReentrantLock lock;
	private final boolean sync;

	DequeArr() {
		this(DEFAULT_CAP, true);
	}

	DequeArr(int initialCap) {
		this(initialCap, true);
	}

	DequeArr(int initialCap, boolean sync) {
		if (initialCap < 0) throw new IllegalArgumentException("Illegal Capacity: " + initialCap);
		this.sync = sync;
		this.h = new Holder(initialCap == 0 ? EMPTY : new Object[initialCap], 0, 0);
	}

	// the builder: copies the elements straight into the holder with no lock ops, the caller may keep the array
	DequeArr(Object[] objects) {
		this.sync = true;
		this.h = new Holder(objects.length == 0 ? new Object[DEFAULT_CAP] : Arrays.copyOf(objects, objects.length, Object[].class), 0, objects.length);
	}

	private static long pack(int head, int end) {
		return ((long) head << 32) | (end & 0xFFFFFFFFL);
	}

	private static int head(long b) {
		return (int) (b >>> 32);
	}

	private static int end(long b) {
		return (int) b;
	}

	// a validated point read: the element at key (negative counts from the end), or END when key is outside the bounds.
	// The out-of-range answer is validated too, so a reader mid-shift retries rather than reporting a size that only
	// existed inside the shift
	private Object read(int key) {
		while (true) {
			Holder x = h;
			int e = x.epoch;
			if ((e & 1) != 0 && !NO_VALIDATE) {
				Thread.onSpinWait();
				continue;
			}
			long b = x.bounds;
			int head = head(b), n = end(b) - head, idx;
			if (key > 0) idx = key > n ? -1 : head + key - 1;
			else idx = key == 0 || n + key < 0 ? -1 : head + n + key;
			// the slot load is an acquire, and so is the bounds load, so the epoch re-read can't float above either
			Object v = idx < 0 ? END : (READ_PLAIN ? x.data[idx] : AA.getAcquire(x.data, idx));
			if (v != TOMBSTONE && (NO_VALIDATE || x.epoch == e)) return v;
		}
	}

	@Override
	public Object get(int key) {
		Object v = read(key);
		if (v == END) throw Arr.outOfRange(key, size());
		return v;
	}

	// ArrayFirst is getE( 1 ); the -1 / empty answer is what the spike's queue cells rely on
	public Object first() {
		Object v = read(1);
		if (v == END) throw Arr.empty();
		return v;
	}

	@Override
	public int size() {
		long b = h.bounds;
		return end(b) - head(b);
	}

	public boolean isEmpty() {
		return size() == 0;
	}

	// the live elements [ from, to ) as a new array, both 0-based and clamped to the current size. Bulk reads copy with
	// plain loads, bail on a tombstone inside the same pass, fence and validate the epoch after, retrying a few times
	// before copying under the writer lock, so steady middle deletes can't starve them
	private Object[] range(int from, int to) {
		for (int tries = 0; tries < BULK_TRIES; tries++) {
			Holder x = h;
			int e = x.epoch;
			if ((e & 1) != 0) {
				Thread.onSpinWait();
				continue;
			}
			long b = x.bounds;
			int head = head(b), n = end(b) - head, lo = Math.min(from, n), len = Math.min(to, n) - lo;
			Object[] d = x.data, out = new Object[len];
			boolean clean = true;
			Object v;
			for (int i = 0; i < len; i++) {
				v = d[head + lo + i];
				// a tombstone inside a stable epoch is a concurrent pop / shift at an end; retry for a clean copy
				if (v == TOMBSTONE) {
					clean = false;
					break;
				}
				out[i] = v;
			}
			// the copy's loads are plain, so fence them before the re-read, as StampedLock.validate does
			VarHandle.acquireFence();
			if (clean && x.epoch == e) return out;
		}
		lock();
		try {
			Holder x = h;
			long b = x.bounds;
			int head = head(b), n = end(b) - head, lo = Math.min(from, n);
			return Arrays.copyOfRange(x.data, head + lo, head + Math.min(to, n));
		}
		finally {
			unlock();
		}
	}

	@Override
	public Object[] toArray() {
		return range(0, Integer.MAX_VALUE);
	}

	public List<Object> toArrayList() {
		return new ArrayList(Arrays.asList(toArray()));
	}

	@Override
	public int indexOf(Object o) {
		return find(o, false);
	}

	public int lastIndexOf(Object o) {
		return find(o, true);
	}

	private int find(Object o, boolean last) {
		for (int tries = 0; tries < BULK_TRIES; tries++) {
			Holder x = h;
			int e = x.epoch;
			if ((e & 1) != 0) {
				Thread.onSpinWait();
				continue;
			}
			long b = x.bounds;
			int found = scan(x.data, head(b), end(b), o, last);
			// the fence belongs HERE, in the caller, not at the bottom of scan(): scan returns a hit early, so a
			// fence below that return leaves the matching slot load plain with nothing between it and the epoch
			// re-read, and ARM64 can hoist the epoch compare above it. A hit is the path most likely to be left
			// unfenced, because it reads as "found it, nothing left to worry about". !sync needs none of this:
			// one owner, so the array must not pay n barriers to protect nobody
			if (SCAN_PLAIN && sync()) VarHandle.acquireFence();
			if (found != DIRTY && x.epoch == e) return found;
		}
		lock();
		try {
			long b = h.bounds;
			return scan(h.data, head(b), end(b), o, last);
		}
		finally {
			unlock();
		}
	}

	// the 0-based index of o, -1 when absent, DIRTY on a tombstone. A tombstone is not "absent": the scan may have
	// landed mid-shift, so it has to retry rather than report a miss
	private static int scan(Object[] d, int head, int end, Object o, boolean last) {
		Object v;
		for (int j = 0, n = end - head; j < n; j++) {
			int i = last ? end - 1 - j : head + j;
			v = SCAN_PLAIN ? d[ i ] : AA.getAcquire( d, i );
			if (v == TOMBSTONE) return DIRTY;
			if (o == null ? v == null : o.equals(v)) return i - head;
		}
		return -1;
	}

	@Override
	public void append(Object o) {
		doAppend(o);
	}

	@Override
	public void prepend(Object o) {
		doPrepend(o);
	}

	@Override
	public void insert(int key, Object o) {
		if (!doInsert(key, o)) throw Arr.outOfRange(key, size());
	}

	@Override
	public boolean addAll(int index, java.util.Collection<Object> c) {
		Object[] a = c.toArray();
		if (a.length == 0) return false;
		lock();
		try {
			Holder x = h;
			long b = x.bounds;
			int head = head(b), end = end(b), n = end - head;
			// List.addAll( index, c ) index is 0-based; reject outside 0 .. size
			if (index < 0 || index > n) throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + n);
			int add = a.length, front = index, back = n - index, need = n + add;
			Object[] d = x.data;
			// whole block under one lock: one tail shift (or grow) then copy the new values
			if (end + add <= d.length) {
				int e = x.epoch;
				EPOCH.setOpaque(x, e + 1);
				VarHandle.storeStoreFence();
				if (back > 0) System.arraycopy(d, head + front, d, head + front + add, back);
				System.arraycopy(a, 0, d, head + front, add);
				BOUNDS.setRelease(x, pack(head, end + add));
				EPOCH.setRelease(x, e + 2);
			}
			else {
				int cap = Math.max(growth(x, n), need);
				Object[] nd = new Object[cap];
				System.arraycopy(d, head, nd, 0, front);
				System.arraycopy(a, 0, nd, front, add);
				System.arraycopy(d, head + front, nd, front + add, back);
				h = new Holder(nd, 0, need);
			}
			return true;
		}
		finally {
			unlock();
		}
	}

	@Override
	public Object pop() {
		Object v = doRemove(-1);
		if (v == END) throw Arr.empty();
		return v;
	}

	public Object shift() {
		Object v = doRemove(1);
		if (v == END) throw Arr.empty();
		return v;
	}

	// -1 is the private sentinel pop() passes to doRemove, so a public deleteAt must reject it: arrayDeleteAt( arr, -1 )
	// and arrayDeleteAt( arr, 0 ) throw rather than popping or reading a tombstone
	@Override
	public Object deleteAt(int key) {
		if (key < 1) throw Arr.outOfRange(key, size());
		Object v = doRemove(key);
		if (v == END) throw Arr.outOfRange(key, size());
		return v;
	}

	@Override
	public Object set(int key, Object o) {
		if (!doPut(key, o)) throw Arr.outOfRange(key, size());
		return o;
	}

	public void resize(int to) {
		lock();
		try {
			Holder x = h;
			long b = x.bounds;
			int head = head(b), end = end(b);
			if (to > end - head) fill(x, head, end, to, null);
		}
		finally {
			unlock();
		}
	}

	public void clear() {
		lock();
		try {
			Holder x = h;
			long b = x.bounds;
			if (end(b) == head(b)) return;
			h = new Holder(new Object[Math.min(x.data.length, DEFAULT_CAP)], 0, 0);
		}
		finally {
			unlock();
		}
	}

	private void doAppend(Object value) {
		lock();
		try {
			appendLocked(h, value);
		}
		finally {
			unlock();
		}
	}

	private void appendLocked(Holder x, Object value) {
		long b = x.bounds;
		int head = head(b), end = end(b);
		if (end == x.data.length) {
			int n = end - head;
			x = grow(x, head, end, 0, growth(x, n) - n);
			head = 0;
			end = n;
		}
		else if (x.data[end] == TOMBSTONE) EPOCH.setRelease(x, x.epoch + 2);
		AA.setRelease(x.data, end, value);
		BOUNDS.setRelease(x, pack(head, end + 1));
	}

	private void doPrepend(Object value) {
		lock();
		try {
			prependLocked(h, value);
		}
		finally {
			unlock();
		}
	}

	private void prependLocked(Holder x, Object value) {
		long b = x.bounds;
		int head = head(b), end = end(b);
		if (head == 0) {
			int n = end - head, front = slack(n);
			x = grow(x, head, end, front, x.data.length - end);
			head = front;
			end = front + n;
		}
		else if (x.data[head - 1] == TOMBSTONE) EPOCH.setRelease(x, x.epoch + 2);
		AA.setRelease(x.data, head - 1, value);
		BOUNDS.setRelease(x, pack(head - 1, end));
	}

	// false when key is outside 1 .. size + 1
	private boolean doInsert(int key, Object value) {
		lock();
		try {
			Holder x = h;
			long b = x.bounds;
			int head = head(b), end = end(b), n = end - head;
			if (key < 1 || key > n + 1) return false;
			if (key == n + 1) {
				appendLocked(x, value);
				return true;
			}
			if (key == 1) {
				prependLocked(x, value);
				return true;
			}
			// middle: shift the shorter side outward into the slack, inside an odd epoch
			Object[] d = x.data;
			int front = key - 1, back = n - front;
			boolean left = head > 0 && (front <= back || end == d.length);
			if (!left && end == d.length) {
				int cap = growth(x, n);
				Object[] nd = new Object[cap];
				System.arraycopy(d, head, nd, 0, front);
				nd[front] = value;
				System.arraycopy(d, head + front, nd, front + 1, back);
				h = new Holder(nd, 0, n + 1);
				return true;
			}
			int e = x.epoch;
			EPOCH.setOpaque(x, e + 1);
			// the odd epoch must be visible before any shifted slot, as StampedLock.tryAcquireWrite
			VarHandle.storeStoreFence();
			if (left) {
				System.arraycopy(d, head, d, head - 1, front);
				AA.setRelease(d, head - 1 + front, value);
				BOUNDS.setRelease(x, pack(head - 1, end));
			}
			else {
				int i = head + front;
				System.arraycopy(d, i, d, i + 1, back);
				AA.setRelease(d, i, value);
				BOUNDS.setRelease(x, pack(head, end + 1));
			}
			EPOCH.setRelease(x, e + 2);
			return true;
		}
		finally {
			unlock();
		}
	}

	// the removed element, or END when key is outside the bounds; -1 is the last element
	private Object doRemove(int key) {
		lock();
		try {
			Holder x = h;
			long b = x.bounds;
			int head = head(b), end = end(b), n = end - head;
			if (key == -1) key = n;
			if (key < 1 || key > n) return END;
			Object[] d = x.data;
			if (key == 1) {
				Object v = d[head];
				BOUNDS.setRelease(x, pack(head + 1, end));
				AA.setRelease(d, head, TOMBSTONE);
				return v;
			}
			if (key == n) {
				Object v = d[end - 1];
				BOUNDS.setRelease(x, pack(head, end - 1));
				AA.setRelease(d, end - 1, TOMBSTONE);
				return v;
			}
			// middle: shift the shorter side in place, as ArrayDeque.delete, inside an odd epoch
			int i = head + key - 1, e = x.epoch, front = key - 1, back = n - key;
			Object v = d[i];
			EPOCH.setOpaque(x, e + 1);
			// the odd epoch must be visible before any shifted slot, as StampedLock.tryAcquireWrite
			VarHandle.storeStoreFence();
			if (front < back) {
				System.arraycopy(d, head, d, head + 1, front);
				BOUNDS.setRelease(x, pack(head + 1, end));
				AA.setRelease(d, head, TOMBSTONE);
			}
			else {
				System.arraycopy(d, i + 1, d, i, back);
				BOUNDS.setRelease(x, pack(head, end - 1));
				AA.setRelease(d, end - 1, TOMBSTONE);
			}
			EPOCH.setRelease(x, e + 2);
			return v;
		}
		finally {
			unlock();
		}
	}

	// false when key < 1; past the end, pads with null and appends as one op
	private boolean doPut(int key, Object value) {
		if (key < 1) return false;
		lock();
		try {
			Holder x = h;
			long b = x.bounds;
			int head = head(b), end = end(b);
			if (key <= end - head) {
				EPOCH.setRelease(x, x.epoch + 2);
				AA.setRelease(x.data, head + key - 1, value);
			}
			else fill(x, head, end, key, value);
			return true;
		}
		finally {
			unlock();
		}
	}

	// grow the array to newN elements, null padded, with last in the final slot
	private void fill(Holder x, int head, int end, int newN, Object last) {
		int n = end - head;
		Object[] d = x.data;
		if (head + newN > d.length) {
			x = grow(x, head, end, 0, Math.max(growth(x, n), newN) - n);
			head = 0;
			end = n;
			d = x.data;
		}
		else {
			// a reader holding older, wider bounds would map a reused slot to a different key
			for (int i = end; i < head + newN; i++) {
				if (d[i] == TOMBSTONE) {
					EPOCH.setRelease(x, x.epoch + 2);
					// the slot stores below are plain, so the bump must be visible first
					if (!FILL_NO_FENCE) VarHandle.storeStoreFence();
					break;
				}
			}
		}
		int newEnd = head + newN;
		for (int i = end; i < newEnd - 1; i++) {
			d[i] = null;
		}
		d[newEnd - 1] = last;
		BOUNDS.setRelease(x, pack(head, newEnd));
	}

	// grows 1.5x like ArrayList, once the live elements fill the capacity
	private static int growth(Holder x, int n) {
		return Math.max(x.data.length, n + slack(n));
	}

	private static int slack(int n) {
		return n == 0 ? FIRST_GROWTH : Math.max(n >> 1, 1);
	}

	// copy the live elements into a new array with the given slack at each end, publish it and return it
	private Holder grow(Holder x, int head, int end, int front, int back) {
		int n = end - head;
		Object[] nd = new Object[front + n + back];
		System.arraycopy(x.data, head, nd, front, n);
		Holder y = new Holder(nd, front, front + n);
		h = y;
		return y;
	}

	// the comparator is user code, so it sorts a private copy unlocked, published only if the holder, bounds and epoch
	// are unchanged. On a conflict it sorts once more under the inflated lock, rather than retrying unbounded
	public void sortIt(Comparator<Object> comp) {
		Holder x;
		long b;
		int e, n;
		Object[] nd;
		lock();
		try {
			x = h;
			e = x.epoch;
			b = x.bounds;
			nd = liveCopy(x, b);
		}
		finally {
			unlock();
		}
		n = end(b) - head(b);
		Arrays.sort(nd, 0, n, comp);
		lock();
		try {
			if (h == x && x.bounds == b && x.epoch == e) {
				h = new Holder(nd, 0, n);
				return;
			}
		}
		finally {
			unlock();
		}
		inflate();
		lock();
		try {
			x = h;
			e = x.epoch;
			b = x.bounds;
			nd = liveCopy(x, b);
			n = end(b) - head(b);
			Arrays.sort(nd, 0, n, comp);
			// the lock is held, so only the comparator itself can have written; publishing would drop its writes
			if (h != x || x.bounds != b || x.epoch != e) throw new ConcurrentModificationException("the array was modified by the comparator while being sorted");
			h = new Holder(nd, 0, n);
		}
		finally {
			unlock();
		}
	}

	@Override
	public void sort(Comparator<Object> comp) {
		sortIt(comp);
	}

	// the live elements at the front of a new array with the holder's capacity
	private static Object[] liveCopy(Holder x, long b) {
		int head = head(b), n = end(b) - head;
		Object[] nd = new Object[Math.max(x.data.length, n)];
		System.arraycopy(x.data, head, nd, 0, n);
		return nd;
	}

	private void lock() {
		if (!sync) return;
		Thread t = Thread.currentThread();
		if (owner == t) {
			holds++;
			return;
		}
		if (lock == null && OWNER.compareAndSet(this, null, t)) {
			holds = 1;
			return;
		}
		slowLock(t);
	}

	private void slowLock(Thread t) {
		ReentrantLock l = lock;
		if (l == null) {
			for (int i = 0; i < SPINS; i++) {
				Thread.onSpinWait();
				if (owner == null && OWNER.compareAndSet(this, null, t)) {
					holds = 1;
					return;
				}
			}
			l = new ReentrantLock();
			if (!LOCK.compareAndSet(this, null, l)) l = lock;
		}
		// once inflated, contended writers park here instead of spinning; only fast-path writers already in flight
		// when the lock was installed can still hold the thin lock, so this spin is bounded
		l.lock();
		int spins = 0;
		while (!OWNER.compareAndSet(this, null, t)) {
			if (++spins < 1024) Thread.onSpinWait();
			else Thread.yield();
		}
		holds = 1;
		viaLock = true;
	}

	private void unlock() {
		if (!sync) return;
		if (--holds > 0) return;
		boolean rl = viaLock;
		viaLock = false;
		OWNER.setRelease(this, null);
		if (rl) lock.unlock();
	}

	private void inflate() {
		if (sync && lock == null) LOCK.compareAndSet(this, null, new ReentrantLock());
	}

	// List.subList( ... ) contract: an independent copy. The synchronizedList this replaced returned a live fail-fast
	// view, which is what the LDEV-6811 review call rejected
	@Override
	public List<Object> subList(int fromIndex, int toIndex) {
		int n = size();
		if (fromIndex < 0) throw new IndexOutOfBoundsException("fromIndex = " + fromIndex);
		if (toIndex > n) throw new IndexOutOfBoundsException("toIndex = " + toIndex);
		if (fromIndex > toIndex) throw new IllegalArgumentException("fromIndex(" + fromIndex + ") > toIndex(" + toIndex + ")");
		return new ArrayList(Arrays.asList(range(fromIndex, toIndex)));
	}

	public boolean sync() {
		return sync;
	}

	// ---- SPIKE only ----
	// everything below exists so the JMH cells and the jcstress harness can drive the model; none of it is in ArrayImpl

	// negative control for jcstress: -Ddeque.novalidate=true skips the epoch checks, to prove the shift tests can see a
	// torn read. Don't port it (LDEV-6811-arrayimpl-deque-port.md)
	static final boolean NO_VALIDATE = Boolean.getBoolean("deque.novalidate");

	// negative control for jcstress: -Ddeque.fillnofence=true leaves fill's slot stores plain after the epoch bump, the
	// code as first ported, so the reuse-by-fill tests can show the ARM reordering
	static final boolean FILL_NO_FENCE = Boolean.getBoolean("deque.fillnofence");

	// item 1 of arrayimpl-read-path-followups.md, the knob shape: -Darray.scanPlain=true reads the slot with a plain
	// load instead of AA.getAcquire, and the caller fences once before re-reading the epoch. range() already ships
	// this shape, so the weaker read is proven safe on this class; the open question is what it is worth. Two
	// rounds, never one: `sync` trades n barriers for one fence, `!sync` drops them outright.
	static final boolean SCAN_PLAIN = Boolean.getBoolean("array.scanPlain");

	// negative control for item 3 of arrayimpl-read-path-followups.md: -Darray.readPlain=true drops the slot load in
	// read() to a plain array read while epoch and bounds stay volatile. Unlike the scan knob this is not a candidate
	// for shipping - it exists so BoundsShiftVsSize can show whether the acquire on the data load is what stops a
	// reader pairing a post-shift bounds with a pre-shift slot. If the plain variant shows nothing, the cell is too
	// weak rather than the code being safe.
	static final boolean READ_PLAIN = Boolean.getBoolean("array.readPlain");

	// unpublished builder: takes ownership of data[ 0, n ) with no lock ops; the volatile store of h publishes the elements
	static DequeArr of(Object[] data, int n) {
		DequeArr a = new DequeArr();
		a.h = new Holder(data, 0, n);
		return a;
	}

	// live walk, one validated point read per step, no lock held while the action runs: what for-in and arrayEach do
	@Override
	public void forEach(Consumer<Object> action) {
		for (int key = 1;; key++) {
			Object v = read(key);
			if (v == END) return;
			action.accept(v);
		}
	}

	boolean inflated() {
		return lock != null;
	}

	// the walk ArrayImpl's LiveIterator does, for the cells that want an iterator rather than a key index
	java.util.Iterator<Object> valueIterator() {
		return new java.util.Iterator<Object>() {
			private int cursor;

			@Override
			public boolean hasNext() {
				return read(cursor + 1) != END;
			}

			@Override
			public Object next() {
				Object v = read(cursor + 1);
				if (v == END) throw new NoSuchElementException();
				cursor++;
				return v;
			}
		};
	}
}
