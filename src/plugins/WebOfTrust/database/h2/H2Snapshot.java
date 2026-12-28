/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import plugins.WebOfTrust.database.DatabaseListener;
import plugins.WebOfTrust.database.DatabaseSnapshot;

/** Reads what was committed when it was opened, see {@link SnapshotPool}. */
final class H2Snapshot extends H2Session implements DatabaseSnapshot {

	private final SnapshotPool mPool;

	/** @param connection Its transaction must have been started. */
	H2Snapshot(Schema schema, H2Connection connection, SnapshotPool pool) {
		super(schema);
		mConnection = connection;
		mPool = pool;
	}

	@Override public synchronized void close() {
		if(mClosed)
			return;

		mClosed = true;
		mObjects.clear();
		mPool.release(this, mConnection);
	}

	/** Objects of a snapshot are never stored. */
	@Override long getIDForReference(Object object) {
		throw newException();
	}

	@Override boolean isDeletionUncommitted(long id) {
		return false;
	}

	@Override public void store(Object object) {
		throw newException();
	}

	@Override public void storeCollection(Object collection, int depth) {
		throw newException();
	}

	@Override public void delete(Object object) {
		throw newException();
	}

	@Override public void deleteCollection(Object collection) {
		throw newException();
	}

	@Override public void commit() {
		throw newException();
	}

	@Override public void rollback() {
		throw newException();
	}

	@Override public void addListener(DatabaseListener listener) {
		throw newException();
	}

	private static UnsupportedOperationException newException() {
		return new UnsupportedOperationException("A snapshot cannot be changed");
	}

}
