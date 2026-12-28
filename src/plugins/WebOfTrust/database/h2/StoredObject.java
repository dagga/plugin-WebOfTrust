/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;

import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.database.Database;

/**
 * What a {@link H2Session} knows about an object in memory. The object has a reference to it, see {@link Persistent#getDatabaseState()}.
 * It only has a weak reference to the object, so the object is forgotten when it is not used anymore.
 * All fields are protected by the lock of the session, except that {@link #isActive()} can be called without it.
 */
final class StoredObject extends WeakReference<Persistent> {

	final H2Session mSession;

	final long mID;

	/** Only used by {@link ObjectMap}: The next object in the same bucket. */
	StoredObject mNext = null;

	/** True if the row of the object exists, including the uncommitted changes. */
	boolean mStored;

	/**
	 * The value of {@link H2Session#mRollbacks} when the fields of the object were read or stored. {@link #NEVER} if they were not yet, so they
	 * have no values. Volatile, so a thread for which {@link #isActive()} is true also sees the fields.
	 */
	private volatile int mActiveSince = NEVER;

	private static final int NEVER = -1;

	StoredObject(H2Session session, long id, Persistent object, boolean stored,
			ReferenceQueue<Persistent> queue) {

		super(object, queue);
		mSession = session;
		mID = id;
		mStored = stored;
	}

	/** @return True if the fields of the object do not have to be read, see {@link Database}. */
	boolean isActive() {
		return mActiveSince == mSession.mRollbacks;
	}

	/** Must be called after the fields were read or stored. */
	void setActive() {
		mActiveSince = mSession.mRollbacks;
	}

	/**
	 * @return True if the fields have values, but there was a rollback since they were read or stored: They may contain changes which were
	 * undone, or which were never stored.
	 */
	boolean isOutdated() {
		return mActiveSince != NEVER && !isActive();
	}

	/** @return True if the fields have values, maybe outdated ones. */
	boolean hasFields() {
		return mActiveSince != NEVER;
	}

}
