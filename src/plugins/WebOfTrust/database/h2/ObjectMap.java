/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

/**
 * The objects in memory, by their ID. A hash table whose entries are the {@link StoredObject}s
 * themselves: A HashMap would need about 50 bytes more per object, and an import or a verification of
 * the Scores can have 400 000 objects in memory. Not thread safe.
 */
final class ObjectMap {

	/** The length is a power of 2. */
	private StoredObject[] mBuckets = new StoredObject[64];

	private int mSize = 0;

	/** @return Null if there is none. */
	StoredObject get(long id) {
		StoredObject result = mBuckets[getBucket(id)];
		while(result != null && result.mID != id)
			result = result.mNext;
		return result;
	}

	/** Replaces the one with the same ID. */
	void put(StoredObject object) {
		remove(get(object.mID));
		if(mSize == mBuckets.length)
			grow();
		insert(object);
		++mSize;
	}

	/** Does nothing if exactly this one is not contained, for example because it was replaced. */
	void remove(StoredObject object) {
		if(object == null)
			return;
		final int bucket = getBucket(object.mID);
		StoredObject previous = null;
		for(StoredObject other = mBuckets[bucket]; other != null; other = other.mNext) {
			if(other == object) {
				if(previous == null)
					mBuckets[bucket] = object.mNext;
				else
					previous.mNext = object.mNext;
				object.mNext = null;
				--mSize;
				return;
			}
			previous = other;
		}
	}

	void clear() {
		mBuckets = new StoredObject[64];
		mSize = 0;
	}

	int size() {
		return mSize;
	}

	private void grow() {
		final StoredObject[] oldBuckets = mBuckets;
		mBuckets = new StoredObject[2 * oldBuckets.length];
		for(StoredObject bucket : oldBuckets) {
			for(StoredObject object = bucket; object != null; ) {
				final StoredObject next = object.mNext;
				insert(object);
				object = next;
			}
		}
	}

	private void insert(StoredObject object) {
		final int bucket = getBucket(object.mID);
		object.mNext = mBuckets[bucket];
		mBuckets[bucket] = object;
	}

	/** The IDs are mostly consecutive numbers, so they need no better distribution. */
	private int getBucket(long id) {
		return (int)id & (mBuckets.length - 1);
	}

}
