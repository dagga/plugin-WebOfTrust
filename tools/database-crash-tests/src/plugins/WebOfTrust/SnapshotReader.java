/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import java.util.Random;

import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.DatabaseSnapshot;
import plugins.WebOfTrust.database.SnapshotSource;

/** Reads the whole database from snapshots again and again, while another thread changes it. Each snapshot must contain exactly the
 *  transactions which were committed when it was opened. */
final class SnapshotReader extends Thread {

	/** An open snapshot prevents that H2 uses the space of old data again. So some stay open for a while. */
	private static final int MAX_WAIT_MS = 200;

	private final Database mDatabase;

	private final CrashModel mModel;

	/** The last transaction whose commit() has returned. */
	private volatile int mLastCommitted;

	private volatile boolean mIsClosing = false;

	private volatile Throwable mError = null;

	private volatile int mSnapshotCount = 0;

	SnapshotReader(Database database, String size, int lastCommitted) {
		mDatabase = database;
		mModel = new CrashModel(size, true);
		mLastCommitted = lastCommitted;
		setDaemon(true);
		start();
	}

	void setLastCommitted(int transaction) {
		mLastCommitted = transaction;
	}

	@Override public void run() {
		final Random random = new Random();
		while(!mIsClosing && mError == null) {
			final int lastCommitted = mLastCommitted;
			try(DatabaseSnapshot snapshot = ((SnapshotSource)mDatabase).openSnapshot()) {
				final int lastCommittedWhenOpened = mLastCommitted;
				Thread.sleep(random.nextInt(MAX_WAIT_MS));
				final int transaction = mModel.read(snapshot);
				// The commit of the next one may have finished although commit() has not returned yet.
				if(transaction < lastCommitted || transaction > lastCommittedWhenOpened + 1)
					throw new IllegalStateException("A snapshot contains transaction " + transaction + ", committed: " + lastCommitted
						+ " to " + lastCommittedWhenOpened);
				++mSnapshotCount;
			} catch(Throwable e) {
				if(!mIsClosing) // Closing the database closes the snapshots
					mError = e;
			}
		}
	}

	/** @throws IllegalStateException If a snapshot was wrong. */
	void check() {
		if(mError != null)
			throw new IllegalStateException("Reading a snapshot failed", mError);
	}

	/** Must be called before the database is closed. The thread may still be reading then. */
	void beforeClose() {
		check();
		mIsClosing = true;
	}

	/** @return The number of snapshots which were read completely. */
	int getSnapshotCount() {
		return mSnapshotCount;
	}

}
