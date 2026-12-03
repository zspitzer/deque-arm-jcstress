package bench;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

/**
 * Unsynchronised {@code ArrayList}, one list call per operation: the floor. Not thread safe, so it only runs in cells
 * where nothing writes concurrently.
 */
final class PlainArr implements Arr {

	private final ArrayList<Object> list;

	// no-arg ArrayList starts empty and allocates on the first add; that is what PlainArr did before cap, so the
	// no-arg path must not take the exact-capacity constructor below
	PlainArr() {
		list = new ArrayList<>();
	}

	// exact capacity: the shape a caller that knows the size up front takes
	PlainArr(int cap) {
		list = new ArrayList<>(cap);
	}

	@Override
	public Object get(int key) {
		int n = list.size();
		if (key > 0) {
			if (key > n) throw Arr.outOfRange(key, n);
			return list.get(key - 1);
		}
		if (key == 0 || n + key < 0) throw Arr.outOfRange(key, n);
		return list.get(n + key);
	}

	@Override
	public int size() {
		return list.size();
	}

	@Override
	public void append(Object value) {
		list.add(value);
	}

	@Override
	public void prepend(Object value) {
		list.add(0, value);
	}

	@Override
	public Object first() {
		if (list.isEmpty()) throw Arr.empty();
		return list.get(0);
	}

	@Override
	public Object pop() {
		if (list.isEmpty()) throw Arr.empty();
		return list.remove(list.size() - 1);
	}

	@Override
	public Object deleteAt(int key) {
		int n = list.size();
		if (key < 1 || key > n) throw Arr.outOfRange(key, n);
		return list.remove(key - 1);
	}

	@Override
	public void forEach(Consumer<Object> action) {
		for (int i = 0, n = list.size(); i < n; i++) {
			action.accept(list.get(i));
		}
	}

	@Override
	public int indexOf(Object value) {
		return list.indexOf(value);
	}

	@Override
	public void sort(Comparator<Object> comp) {
		list.sort(comp);
	}

	@Override
	public Object[] toArray() {
		return list.toArray();
	}

	@Override
	public boolean addAll(int index, java.util.Collection<Object> c) {
		return list.addAll(index, c);
	}

	// ArrayList's live fail-fast view, the shape ArrayImpl no longer returns
	@Override
	public List<Object> subList(int fromIndex, int toIndex) {
		return list.subList(fromIndex, toIndex);
	}

	// List.add( index, value ), 1-based like CFML: key size + 1 appends, anything outside 1 .. size + 1 throws
	@Override
	public void insert(int key, Object value) {
		int n = list.size();
		if (key < 1 || key > n + 1) throw Arr.outOfRange(key, n);
		list.add(key - 1, value);
	}

	// setE: replace the element at a 1-based key and return the value stored
	@Override
	public Object set(int key, Object value) {
		int n = list.size();
		if (key < 1 || key > n) throw Arr.outOfRange(key, n);
		list.set(key - 1, value);
		return value;
	}

}
