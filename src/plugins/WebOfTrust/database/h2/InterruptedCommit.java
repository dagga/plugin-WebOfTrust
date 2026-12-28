/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;

import org.h2.Driver;
import org.h2.engine.Database;
import org.h2.engine.SessionLocal;
import org.h2.jdbc.JdbcConnection;
import org.h2.message.DbException;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.tx.Transaction;

import freenet.support.Logger;

/**
 * Undoes a transaction whose commit was interrupted, for example because the node was killed. H2 2.6.260 does not handle that:
 *
 * It has a log of the old values of the transaction. A commit adds a marker to the end of the log, converts the changed entries of the tables
 * to committed ones, and deletes the log. If much was changed, it writes the file meanwhile. If the marker is there when the database is
 * opened, H2 calls {@link Transaction#commit()} to convert the remaining entries. But that does nothing for a transaction which has the status
 * "committed" already. Then the other entries stay invisible, so only a part of the transaction is there, and changing one of them never
 * returns.
 *
 * But the log is still complete. So this deletes the marker, and opens the database again: Then H2 undoes the transaction, as if the commit
 * had not begun. No transaction gets lost whose commit had returned, because it only returns after the file without the log was written. This
 * needs WRITE_DELAY=0.
 */
final class InterruptedCommit {

	/** The private org.h2.mvstore.tx.TransactionStore.LOG_ID_MASK: These bits of the key of an entry of the log are its number. The marker has
	 *  the largest one. */
	private static final long LOG_ID_MASK = (1L << 40) - 1;

	/**
	 * Use this instead of {@link Driver#connect(String, Properties)}.
	 *
	 * Synchronized because after a write error, {@link H2Database} and a {@link H2Snapshot} can open the file again at the same time: The first
	 * one must finish this before the second one connects.
	 */
	static synchronized Connection connect(Driver driver, String url, Properties login) throws SQLException {
		Connection connection = driver.connect(url, login);
		if(!removeMarkers(connection))
			return connection;

		connection.close(); // Also closes the database because there is no other connection
		Logger.warning(InterruptedCommit.class, "A commit was interrupted, probably because the node was killed. Undoing the transaction.");
		connection = driver.connect(url, login);
		if(removeMarkers(connection)) {
			connection.close();
			throw new SQLException("Undoing an interrupted commit failed");
		}
		return connection;
	}

	/** Closes the connection if it throws.
	 *  @return False if there was none, which is the normal case. */
	private static boolean removeMarkers(Connection connection) throws SQLException {
		try {
			final Database database = ((SessionLocal)connection.unwrap(JdbcConnection.class).getSession()).getDatabase();
			// Then the database was open already, and the other connection may be committing.
			if(database.getSessions(false).length > 1)
				return false;

			final MVStore store = database.getStore().getMvStore();
			boolean result = false;
			for(Transaction transaction : database.getStore().getTransactionStore().getOpenTransactions()) {
				if(transaction.getStatus() != Transaction.STATUS_COMMITTED)
					continue;
				final MVMap<Long, Object> log = store.openMap("undoLog." + transaction.getId(), new MVMap.Builder<Long, Object>());
				final Long marker = log.lastKey();
				if(marker == null || (marker & LOG_ID_MASK) != LOG_ID_MASK)
					throw new SQLException("The log of an interrupted commit has no marker: " + marker);
				log.remove(marker);
				result = true;
			}
			if(result)
				store.commit();
			return result;
		} catch(SQLException e) {
			connection.close();
			throw e;
		} catch(RuntimeException e) {
			// Of the internal classes of H2, if it has closed the database meanwhile because of an error in another thread.
			connection.close();
			throw DbException.toSQLException(e);
		}
	}

}
