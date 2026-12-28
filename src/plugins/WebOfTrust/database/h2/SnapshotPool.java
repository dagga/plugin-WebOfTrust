/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.io.File;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingDeque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import freenet.support.Logger;

/**
 * Opens the {@link H2Snapshot}s. Each has its own connection to the database, so it needs none of the
 * locks of {@link H2Database}. The connections are used again, because it takes much longer to open
 * one and to prepare its statements than to start a transaction.
 */
final class SnapshotPool {

	/** More snapshots can be open, but their connections are closed afterwards. */
	private static final int MAX_UNUSED_CONNECTIONS = 8;

	/**
	 * SNAPSHOT is the lowest level at which all statements see the same commit: With REPEATABLE READ, H2
	 * decides separately for each table, when it is used for the first time.
	 */
	private static final String SET_ISOLATION_LEVEL
		= "SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL SNAPSHOT";

	/** H2 takes the snapshot of all tables at the first statement of a transaction, whatever it reads. */
	private static final String TAKE_SNAPSHOT = "SELECT 1";

	private final File mFile;

	private final Schema mSchema;

	/** The last one which was used is used first. */
	private final BlockingDeque<H2Connection> mUnusedConnections
		= new LinkedBlockingDeque<H2Connection>(MAX_UNUSED_CONNECTIONS);

	private final Set<H2Snapshot> mSnapshots = ConcurrentHashMap.newKeySet();

	/**
	 * The write lock is only taken to set {@link #mClosed}. While the read lock is held it does not
	 * change, so {@link #close()} knows all connections. No other lock is taken while holding it.
	 */
	private final ReadWriteLock mLock = new ReentrantReadWriteLock();

	private boolean mClosed = false;

	SnapshotPool(File file, Schema schema) {
		mFile = file;
		mSchema = schema;
	}

	H2Snapshot open() {
		mLock.readLock().lock();
		try {
			if(mClosed)
				throw new DatabaseException("The database is closed");
			final H2Snapshot result = new H2Snapshot(mSchema, startTransaction(), this);
			mSnapshots.add(result);
			return result;
		} catch(SQLException e) {
			throw new DatabaseException(e);
		} finally {
			mLock.readLock().unlock();
		}
	}

	/** @return The number of snapshots which were not closed yet. */
	int size() {
		return mSnapshots.size();
	}

	private H2Connection startTransaction() throws SQLException {
		H2Connection connection;
		while((connection = mUnusedConnections.pollFirst()) != null) {
			try {
				connection.query(TAKE_SNAPSHOT).close();
				return connection;
			} catch(SQLException e) {
				// H2 closed the database because of an error, and with it all of its connections.
				Logger.warning(this, "Connection is not usable anymore, trying another one", e);
				close(connection);
			}
		}

		// If H2 closed the database this opens it again, as H2Database.rollback() does.
		connection = H2Database.connect(mFile, H2Database.MUST_EXIST);
		try {
			connection.setAutoCommit(false);
			connection.execute(SET_ISOLATION_LEVEL);
			connection.query(TAKE_SNAPSHOT).close();
			return connection;
		} catch(SQLException e) {
			close(connection);
			throw e;
		}
	}

	/** Only to be called by {@link H2Snapshot#close()}. */
	void release(H2Snapshot snapshot, H2Connection connection) {
		boolean isUsable = false;
		try {
			connection.rollback(); // Otherwise H2 would keep the old data until the next use
			isUsable = true;
		} catch(SQLException e) {
			Logger.warning(this, "Connection is not usable anymore", e);
		}

		mLock.readLock().lock();
		try {
			mSnapshots.remove(snapshot);
			if(isUsable && !mClosed && mUnusedConnections.offerFirst(connection))
				return;
		} finally {
			mLock.readLock().unlock();
		}
		close(connection);
	}

	/** Afterwards there are no connections anymore. Waits for statements which are being executed. */
	void close() {
		mLock.writeLock().lock();
		mClosed = true;
		mLock.writeLock().unlock();

		for(H2Snapshot snapshot : mSnapshots)
			snapshot.close();
		final List<H2Connection> unused = new ArrayList<H2Connection>();
		mUnusedConnections.drainTo(unused);
		for(H2Connection connection : unused)
			close(connection);
	}

	private void close(H2Connection connection) {
		try {
			connection.close();
		} catch(SQLException e) {
			Logger.warning(this, "Closing a connection failed", e);
		}
	}

}
