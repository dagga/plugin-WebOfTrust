/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

import plugins.WebOfTrust.database.ObjectSet;

/**
 * Contains the IDs of the objects which a query returned. The objects are read from the database when they are obtained. The ones which were
 * deleted since the query are skipped.
 */
final class H2ObjectSet<Type> implements ObjectSet<Type> {

	private final H2Database mDatabase;

	private final List<ClassMapping> mClasses = new ArrayList<ClassMapping>();

	private final List<Long> mIDs = new ArrayList<Long>();

	private final Iterator<Type> mIterator = iterator();

	H2ObjectSet(H2Database database) {
		mDatabase = database;
	}

	void add(ClassMapping clazz, long id) {
		mClasses.add(clazz);
		mIDs.add(id);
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
		return (Type)mDatabase.getActiveObject(mClasses.get(index), mIDs.get(index));
	}

	@Override public int size() {
		return mIDs.size();
	}

	@Override public boolean isEmpty() {
		return mIDs.isEmpty();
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
