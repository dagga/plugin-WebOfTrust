/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;

import plugins.WebOfTrust.database.ObjectSet;

/**
 * Contains the IDs of the objects which a query returned. The objects are read from the database when they are obtained. The ones which were
 * deleted since the query are skipped.
 */
final class H2ObjectSet<Type> implements ObjectSet<Type> {

	private final H2Session mSession;

	private ClassMapping[] mClasses = new ClassMapping[16];

	private long[] mIDs = new long[16];

	private int mSize = 0;

	private final Iterator<Type> mIterator = iterator();

	H2ObjectSet(H2Session session) {
		mSession = session;
	}

	void add(ClassMapping clazz, long id) {
		if(mSize == mIDs.length) {
			mClasses = Arrays.copyOf(mClasses, 2 * mSize);
			mIDs = Arrays.copyOf(mIDs, 2 * mSize);
		}
		mClasses[mSize] = clazz;
		mIDs[mSize++] = id;
	}

	@Override public boolean hasNext() {
		return mIterator.hasNext();
	}

	@Override public Type next() {
		return mIterator.next();
	}

	/** @return Null if the object was deleted since the query. */
	@SuppressWarnings("unchecked")
	@Override public Type get(int index) {
		Objects.checkIndex(index, mSize);
		return (Type)mSession.getActiveObject(mClasses[index], mIDs[index]);
	}

	@Override public int size() {
		return mSize;
	}

	@Override public boolean isEmpty() {
		return mSize == 0;
	}

	@Override public Iterator<Type> iterator() {
		return new Iterator<Type>() {
			private int mNextIndex = 0;

			/** The object at the index before {@link #mNextIndex} if {@link #hasNext()} was called after {@link #next()}, otherwise null. */
			private Type mNext = null;

			@Override public boolean hasNext() {
				while(mNext == null && mNextIndex < size())
					mNext = get(mNextIndex++);
				return mNext != null;
			}

			@Override public Type next() {
				if(!hasNext())
					throw new NoSuchElementException();
				final Type result = mNext;
				mNext = null;
				return result;
			}

			@Override public void remove() {
				throw new UnsupportedOperationException();
			}
		};
	}

}
