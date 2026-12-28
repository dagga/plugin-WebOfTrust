/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;

import plugins.WebOfTrust.Persistent;

/**
 * What a {@link H2Database} knows about an object in memory. The object has a reference to it, see {@link Persistent#getDatabaseState()}.
 * It only has a weak reference to the object, so the object is forgotten when it is not used anymore.
 * All fields are protected by the lock of the database, except that {@link #mActive} can be read without it.
 */
final class StoredObject extends WeakReference<Persistent> {

	final H2Database mDatabase;

	final long mID;

	/** True if the row of the object exists, including the uncommitted changes. */
	boolean mStored;

	/** True if the fields of the object were read or stored. Volatile, so a thread which sees true also sees the fields. */
	volatile boolean mActive;

	StoredObject(H2Database database, long id, Persistent object, boolean stored, boolean active, ReferenceQueue<Persistent> queue) {
		super(object, queue);
		mDatabase = database;
		mID = id;
		mStored = stored;
		mActive = active;
	}

}
