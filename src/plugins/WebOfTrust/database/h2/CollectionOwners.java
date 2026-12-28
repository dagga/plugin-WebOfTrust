/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;

/**
 * Remembers to which persistent objects the collections in memory belong, for
 * {@link H2Session#refresh(Object)}. Does not prevent their garbage collection. Not thread safe.
 */
final class CollectionOwners {

	/** Compares the collections with ==. */
	private static final class Key extends WeakReference<Object> {
		private final int mHashCode;

		Key(Object collection, ReferenceQueue<Object> queue) {
			super(collection, queue);
			mHashCode = System.identityHashCode(collection);
		}

		@Override public int hashCode() {
			return mHashCode;
		}

		@Override public boolean equals(Object other) {
			if(this == other)
				return true;
			final Object collection = get();
			return collection != null && other instanceof Key && ((Key)other).get() == collection;
		}
	}

	private final Map<Key, StoredObject> mOwners = new HashMap<Key, StoredObject>();

	/** Contains the keys of {@link #mOwners} whose collection was garbage collected. */
	private final ReferenceQueue<Object> mCollected = new ReferenceQueue<Object>();

	void put(Object collection, StoredObject owner) {
		Reference<?> key;
		while((key = mCollected.poll()) != null)
			mOwners.remove(key);
		mOwners.put(new Key(collection, mCollected), owner);
	}

	/** @return Null if it is unknown. */
	StoredObject get(Object collection) {
		return mOwners.get(new Key(collection, null));
	}

	int size() {
		return mOwners.size();
	}

}
