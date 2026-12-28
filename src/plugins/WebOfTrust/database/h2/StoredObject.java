/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;

import plugins.WebOfTrust.Persistent;

/**
 * What a {@link H2Session} knows about an object in memory. The object has a reference to it, see {@link Persistent#getDatabaseState()}.
 * It only has a weak reference to the object, so the object is forgotten when it is not used anymore.
 * All fields are protected by the lock of the session, except that {@link #mActive} can be read without it.
 */
final class StoredObject extends WeakReference<Persistent> {

	final H2Session mSession;

	final long mID;

	/** Only used by {@link ObjectMap}: The next object in the same bucket. */
	StoredObject mNext = null;

	/** True if the row of the object exists, including the uncommitted changes. */
	boolean mStored;

	/** True if the fields of the object were read or stored. Volatile, so a thread which sees true also sees the fields. */
	volatile boolean mActive;

	StoredObject(H2Session session, long id, Persistent object, boolean stored, boolean active,
			ReferenceQueue<Persistent> queue) {


		super(object, queue);
		mSession = session;
		mID = id;
		mStored = stored;
		mActive = active;
	}

}
