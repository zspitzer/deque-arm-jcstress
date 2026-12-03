package bench;

import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

/**
 * The CFML-level array operations the cells exercise, 1-based like CFML. {@code get} takes negative keys from the
 * end ({@code -1} is the last element), as {@code ListAsArray.getE} does.
 */
interface Arr {

	Object get(int key);

	int size();

	void append(Object value);

	void prepend(Object value);

	Object first();

	Object pop();

	Object deleteAt(int key);

	void forEach(Consumer<Object> action);

	// ArrayImpl.indexOf: the 0-based index of the first element equal to value, -1 when absent, as List.indexOf and
	// contains() read it. The CFML-facing 1-based key is ArrayFind.find, which does its own keyed loop and never calls
	// this, so arrayDelete( arr, value ) maps through ArrayFind, not through indexOf directly
	int indexOf(Object value);

	void sort(Comparator<Object> comp);

	// a copy of the elements, what serializeJson snapshots through (JSONConverter._serializeList)
	Object[] toArray();

	// List.add( index, value ), 1-based like CFML arrayInsert: key size + 1 appends, outside 1 .. size + 1 throws
	void insert(int key, Object value);

	// setE: replace the element at a 1-based key, returning the value stored
	Object set(int key, Object value);

	// List.addAll( index, c ) with a 0-based index, as ArrayImpl implements it since the LDEV-6811 review: the whole
	// block under one writer lock, index valid in 0 .. size, false for an empty collection
	boolean addAll(int index, java.util.Collection<Object> c);

	// List.subList( from, to ), 0-based. ArrayImpl returns an independent copy; the synchronizedList it replaced
	// returned a live fail-fast view, which is what the review call rejected
	List<Object> subList(int fromIndex, int toIndex);

	static IndexOutOfBoundsException outOfRange(int key, int size) {
		return new IndexOutOfBoundsException("Array index [" + key + "] out of range, array size is [" + size + "]");
	}

	static IllegalStateException empty() {
		return new IllegalStateException("array is empty");
	}
}
