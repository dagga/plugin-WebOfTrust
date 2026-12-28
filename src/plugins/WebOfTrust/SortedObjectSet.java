/* This code is part of WoT, a plugin for Freenet. It is distributed 
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.function.ToLongFunction;

import plugins.WebOfTrust.database.ObjectSet;

/**
 * Sorts an {@link ObjectSet} in memory, for values by which the database cannot sort because they
 * are not stored in a field of their own.
 *
 * Only keeps the values in memory, the objects are obtained again when they are used.
 *
 * Objects with equal values are not in their previous order! They are in the order in which the
 * db4o function sortBy() returns them, which was used before this class: The web interface shows it.
 * It only depends on the previous order and the values, so it is the same at each query. */
final class SortedObjectSet<Type> implements ObjectSet<Type> {

	private final ObjectSet<Type> mObjectSet;

	/** The values by which to sort. The index is the one of the object in {@link #mObjectSet}. */
	private final long[] mValues;

	/** The indices in {@link #mObjectSet} in the sorted order. */
	private final int[] mOrder;

	private int mNext = 0;


	/** @param descending If true, the objects with the highest values are the first ones. */
	SortedObjectSet(ObjectSet<Type> objectSet, ToLongFunction<Type> value, boolean descending) {
		mObjectSet = objectSet;
		mValues = new long[objectSet.size()];
		mOrder = new int[mValues.length];
		for(int i = 0; i < mValues.length; ++i) {
			mValues[i] = value.applyAsLong(objectSet.get(i));
			mOrder[i] = i;
		}
		sort(descending);
	}

	/** The same Quicksort as in class Algorithms4 of db4o. */
	private void sort(boolean descending) {
		final Deque<int[]> ranges = new ArrayDeque<int[]>();
		ranges.push(new int[] { 0, mOrder.length - 1 });
		while(!ranges.isEmpty()) {
			final int[] range = ranges.pop();
			final int from = range[0];
			final int to = range[1];
			if(from >= to)
				continue;

			// The pivot stays at index "to" until the end, "right" only leaves it downwards.
			int left = from;
			int right = to;
			while(left < right) {
				while(left < right && compare(left, to, descending) < 0)
					++left;
				while(left < right && compare(right, to, descending) >= 0)
					--right;
				swap(left, right);
			}
			swap(to, right);
			ranges.push(new int[] { from, right - 1 });
			ranges.push(new int[] { right + 1, to });
		}
	}

	private int compare(int left, int right, boolean descending) {
		final int result = Long.compare(mValues[mOrder[left]], mValues[mOrder[right]]);
		return descending ? -result : result;
	}

	private void swap(int left, int right) {
		final int previousLeft = mOrder[left];
		mOrder[left] = mOrder[right];
		mOrder[right] = previousLeft;
	}

	@Override public boolean hasNext() {
		return mNext < mOrder.length;
	}

	@Override public Type next() {
		return get(mNext++);
	}

	@Override public Type get(int index) {
		return mObjectSet.get(mOrder[index]);
	}

	@Override public int size() {
		return mOrder.length;
	}

	@Override public boolean isEmpty() {
		return mOrder.length == 0;
	}

	@Override public Iterator<Type> iterator() {
		return new Iterator<Type>() {
			private int mNextOfIterator = 0;

			@Override public boolean hasNext() {
				return mNextOfIterator < mOrder.length;
			}

			@Override public Type next() {
				return get(mNextOfIterator++);
			}
		};
	}

}
