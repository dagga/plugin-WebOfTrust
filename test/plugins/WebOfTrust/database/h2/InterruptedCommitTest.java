/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;

import org.h2.Driver;
import org.h2.engine.Constants;
import org.h2.engine.SessionLocal;
import org.h2.jdbc.JdbcConnection;
import org.h2.mvstore.tx.Transaction;
import org.h2.store.fs.FileBase;
import org.h2.store.fs.FilePath;
import org.h2.store.fs.FilePathWrapper;
import org.h2.store.fs.disk.FilePathDisk;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.rules.Timeout;

/**
 * Tests {@link InterruptedCommit}, and what else happens if the process is killed during the commit or
 * the rollback of a large transaction.
 *
 * H2 writes the file more than once during such a commit. A process which is killed leaves the file as
 * it was after one of the writes, so this copies it after each, and opens each of the copies.
 */
public final class InterruptedCommitTest {

	/** The write buffer of H2 depends on the maximal memory of the JVM. This is enough for 512 MiB. */
	private static final int ROWS = 60 * 1000;

	/** The number, the sum of the IDs and the sum of the values of the rows. */
	private static final String CONTENT = "SELECT COUNT(*), SUM(ID), SUM(V) FROM T";

	/** An UPDATE of a row of an unfinished transaction never returns. */
	@Rule public final Timeout mTimeout = Timeout.seconds(300);

	@Rule public final TemporaryFolder mTempFolder = new TemporaryFolder();

	private int mFileCount = 0;

	private String mContentBefore;
	private String mContentAfter;

	@Before public void setUp() {
		FilePath.register(new RecordingFilePath());
		RecordingFilePath.sCopies = null;
	}


	/** Copies the file after each write, while {@link #sCopies} is not null. */
	public static final class RecordingFilePath extends FilePathWrapper {

		static volatile List<File> sCopies = null;

		@Override public String getScheme() {
			return "recording";
		}

		@Override public FileChannel open(String mode) throws IOException {
			final File file = new File(getBase().toString());
			return new FileBase() {
				private final FileChannel mChannel = new FilePathDisk().getPath(file.getPath()).open(mode);

				@Override public synchronized int write(ByteBuffer source, long position) throws IOException {
					final int result = mChannel.write(source, position);
					final List<File> copies = sCopies;
					if(copies != null) {
						final File copy = new File(file.getParentFile(), "copy" + System.nanoTime() + ".mv.db");
						Files.copy(file.toPath(), copy.toPath());
						copies.add(copy);
					}
					return result;
				}

				@Override public int write(ByteBuffer source) throws IOException {
					throw new UnsupportedOperationException("H2 always passes the position");
				}

				@Override public int read(ByteBuffer target, long position) throws IOException {
					return mChannel.read(target, position);
				}

				@Override public int read(ByteBuffer target) throws IOException {
					return mChannel.read(target);
				}

				@Override public long position() throws IOException {
					return mChannel.position();
				}

				@Override public FileChannel position(long position) throws IOException {
					mChannel.position(position);
					return this;
				}

				@Override public long size() throws IOException {
					return mChannel.size();
				}

				@Override public FileChannel truncate(long size) throws IOException {
					mChannel.truncate(size);
					return this;
				}

				@Override public void force(boolean metaData) { }

				/** Not the content, like {@link SafeFilePath}: Windows would not allow to copy it. */
				@Override public FileLock tryLock(long position, long size, boolean shared) throws IOException {
					return mChannel.tryLock(Long.MAX_VALUE - 1, 1, shared);
				}

				@Override protected void implCloseChannel() throws IOException {
					mChannel.close();
				}
			};
		}
	}

	private interface Operation {
		void execute() throws SQLException;
	}

	/** @return What the file was like after each write during the operation. */
	private static List<File> record(Operation operation) throws SQLException {
		final List<File> result = new ArrayList<File>();
		RecordingFilePath.sCopies = result;
		try {
			operation.execute();
		} finally {
			RecordingFilePath.sCopies = null;
		}
		return result;
	}

	/** With the settings of {@link H2Database} which decide when H2 writes, and which space it uses again. */
	private static String getURL(File file) {
		final String path = file.getPath();
		return "jdbc:h2:recording:" + path.substring(0, path.length() - ".mv.db".length())
			+ ";WRITE_DELAY=0;RETENTION_TIME=0;MAX_COMPACT_TIME=0;PAGE_SIZE=4096;ANALYZE_AUTO=0"
			+ ";DB_CLOSE_ON_EXIT=FALSE;TRACE_LEVEL_FILE=0";
	}

	private static Properties getLogin() {
		final Properties result = new Properties();
		result.setProperty("user", "sa");
		result.setProperty("password", "");
		return result;
	}

	private static Connection open(File file) throws SQLException {
		return InterruptedCommit.connect(new Driver(), getURL(file), getLogin());
	}

	private static Connection openWithoutRecovery(File file) throws SQLException {
		return new Driver().connect(getURL(file), getLogin());
	}

	private static void execute(Connection connection, String sql) throws SQLException {
		final Statement statement = connection.createStatement();
		try {
			statement.execute(sql);
		} finally {
			statement.close();
		}
	}

	private static String query(Connection connection, String sql) throws SQLException {
		final Statement statement = connection.createStatement();
		try {
			final ResultSet result = statement.executeQuery(sql);
			final StringBuilder text = new StringBuilder();
			while(result.next()) {
				for(int i = 1; i <= result.getMetaData().getColumnCount(); ++i)
					text.append(result.getString(i)).append(' ');
			}
			return text.toString();
		} finally {
			statement.close();
		}
	}

	/** Also compares the table with its index. */
	private static String getContent(Connection connection) throws SQLException {
		final String result = query(connection, CONTENT);
		assertEquals(result, query(connection, CONTENT + " USE INDEX(I) WHERE V >= 0"));
		return result;
	}

	/** @return The connection of a transaction which changed much, but is neither committed nor rolled back. */
	private Connection startTransaction() throws SQLException {
		final Connection connection = open(new File(mTempFolder.getRoot(), "database" + ++mFileCount + ".mv.db"));
		execute(connection, "CREATE TABLE T(ID BIGINT PRIMARY KEY, V BIGINT, TEXT VARCHAR)");
		execute(connection, "CREATE INDEX I ON T(V)");
		execute(connection, "INSERT INTO T SELECT X, X, 'a' FROM SYSTEM_RANGE(1, " + ROWS + ")");
		mContentBefore = getContent(connection);
		connection.setAutoCommit(false);
		execute(connection, "UPDATE T SET V = V + 1000000 WHERE MOD(ID, 3) = 0");
		execute(connection, "DELETE FROM T WHERE MOD(ID, 3) = 1");
		execute(connection, "INSERT INTO T SELECT X, X, 'b' FROM SYSTEM_RANGE(" + (ROWS + 1) + ", " + 2 * ROWS + ")");
		// Rows which are changed more than once
		execute(connection, "UPDATE T SET V = V + 1000000, TEXT = 'c' WHERE MOD(ID, 6) = 0");
		execute(connection, "DELETE FROM T WHERE MOD(ID, 12) = 0");
		execute(connection, "INSERT INTO T SELECT X * 12, X, 'd' FROM SYSTEM_RANGE(1, " + ROWS / 24 + ")");
		mContentAfter = getContent(connection);
		assertFalse(mContentBefore.equals(mContentAfter));
		return connection;
	}

	/** Opens the file as after a crash, and checks that the database still works.
	 *  Then deletes the file.
	 *  @return The content after it was opened. */
	private static String recover(File file) throws Exception {
		final String result;
		Connection connection = open(file);
		try {
			result = getContent(connection);
			execute(connection, "UPDATE T SET V = V + 1");
			execute(connection, "UPDATE T SET V = V - 1");
			assertEquals(result, getContent(connection));
		} finally {
			connection.close();
		}
		connection = open(file);
		try {
			assertEquals(result, getContent(connection));
		} finally {
			connection.close();
		}
		Files.delete(file.toPath()); // Many large files
		return result;
	}

	/** @return The number of transactions which H2 did not finish although it began to commit them. */
	private static int countInterruptedCommits(Connection connection) throws SQLException {
		int result = 0;
		for(Transaction transaction : ((SessionLocal)connection.unwrap(JdbcConnection.class).getSession())
				.getDatabase().getStore().getTransactionStore().getOpenTransactions()) {
			if(transaction.getStatus() == Transaction.STATUS_COMMITTED)
				++result;
		}
		return result;
	}

	/** @return The files of {@link #record(Operation)} in which H2 does not finish a commit, without changing them. */
	private List<File> getInterruptedCommits(List<File> copies) throws Exception {
		final List<File> result = new ArrayList<File>();
		for(File copy : copies) {
			final File opened = new File(mTempFolder.getRoot(), "opened.mv.db");
			Files.copy(copy.toPath(), opened.toPath(), StandardCopyOption.REPLACE_EXISTING);
			final Connection connection = openWithoutRecovery(opened);
			if(countInterruptedCommits(connection) > 0)
				result.add(copy);
			connection.close();
		}
		assertFalse("H2 does not need this anymore, or the transaction is too small", result.isEmpty());
		return result;
	}

	/** {@link InterruptedCommit} depends on the internals of H2, and so does the safety of the database if the node is killed. */
	@Test public void testVersion() {
		assertEquals("Before using another version, check whether H2 finishes an interrupted commit now, and repeat tools/database-crash-tests/",
			"2.6.260", Constants.VERSION);
	}

	@Test public void testKillDuringCommit() throws Exception {
		final Connection connection = startTransaction();
		final List<File> copies = record(connection::commit);
		connection.close();
		getInterruptedCommits(copies);

		boolean isCommitted = false;
		for(int i = 0; i < copies.size(); ++i) {
			final String content = recover(copies.get(i));
			if(content.equals(mContentAfter))
				isCommitted = true;
			else {
				assertEquals("Copy " + i + " of " + copies.size(), mContentBefore, content);
				assertFalse("It must not go back", isCommitted);
			}
		}
		assertTrue("The commit returned after the last write", isCommitted);
	}

	/** The recovery is killed after each of its writes, and the next one, too. */
	@Test public void testKillDuringRecovery() throws Exception {
		final Connection connection = startTransaction();
		final List<File> copies = record(connection::commit);
		connection.close();
		final List<File> interrupted = getInterruptedCommits(copies);
		File file = interrupted.get(interrupted.size() / 2);

		int kills = 0;
		for(int start = 1; start <= 4; ++start) {
			final Connection[] recovered = new Connection[1];
			final File opened = file;
			final List<File> copiesOfRecovery = record(() -> recovered[0] = open(opened));
			assertEquals(mContentBefore, getContent(recovered[0]));
			recovered[0].close();
			kills += copiesOfRecovery.size();
			file = new File(mTempFolder.getRoot(), "killed" + start + ".mv.db");
			Files.copy(copiesOfRecovery.get(copiesOfRecovery.size() / 3).toPath(), file.toPath());
			for(File copy : copiesOfRecovery)
				assertEquals("Start " + start, mContentBefore, recover(copy));
		}
		assertTrue("The recovery must consist of several writes: " + kills, kills > 10);
	}

	/** A previous version, or another program, may have opened the file. */
	@Test public void testOpenedWithoutRecoveryBefore() throws Exception {
		final Connection connection = startTransaction();
		final List<File> copies = record(connection::commit);
		connection.close();
		for(File copy : getInterruptedCommits(copies)) {
			for(int i = 0; i < 2; ++i)
				openWithoutRecovery(copy).close();
			assertEquals(mContentBefore, recover(copy));
		}
	}

	/** While the first transaction is committed the second one is open, so both are undone. */
	@Test public void testOtherTransaction() throws Exception {
		final Connection connection = startTransaction();
		final Connection other = openWithoutRecovery(new File(mTempFolder.getRoot(), "database" + mFileCount + ".mv.db"));
		other.setAutoCommit(false);
		execute(other, "UPDATE T SET V = 1 WHERE MOD(ID, 3) = 2 AND ID <= " + ROWS);
		final List<File> copies = record(connection::commit);
		other.rollback();
		other.close();
		connection.close();
		for(File copy : getInterruptedCommits(copies))
			assertEquals(mContentBefore, recover(copy));
	}

	/** After a write error, H2Database and a new snapshot can open the file again at the same time. */
	@Test public void testOpenedTwiceAtTheSameTime() throws Exception {
		final Connection connection = startTransaction();
		final List<File> copies = record(connection::commit);
		connection.close();
		final File interrupted = getInterruptedCommits(copies).get(0);
		for(int i = 0; i < 20; ++i) {
			final File file = new File(mTempFolder.getRoot(), "twice.mv.db");
			Files.copy(interrupted.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
			final CyclicBarrier start = new CyclicBarrier(2);
			final Callable<Connection> open = () -> {
				start.await();
				return open(file);
			};
			final FutureTask<Connection> other = new FutureTask<Connection>(open);
			new Thread(other).start();
			final Connection first = open.call();
			final Connection second = other.get();
			assertEquals(mContentBefore, getContent(first));
			assertEquals(mContentBefore, getContent(second));
			assertEquals(0, countInterruptedCommits(first));
			first.close();
			second.close();
		}
	}

	/** For example a snapshot is opened then. The transaction must not be touched. */
	@Test public void testConnectDuringCommit() throws Exception {
		final Connection connection = startTransaction();
		final File file = new File(mTempFolder.getRoot(), "database" + mFileCount + ".mv.db");
		final Throwable[] error = new Throwable[1];
		final Thread committer = new Thread(() -> {
			try {
				connection.commit();
			} catch(Throwable e) {
				error[0] = e;
			}
		});
		committer.start();
		int count = 0;
		do {
			open(file).close();
			++count;
		} while(committer.isAlive());
		committer.join();
		assertEquals(null, error[0]);
		assertTrue(count > 1);
		assertEquals(mContentAfter, getContent(connection));
		connection.close();
		assertEquals(mContentAfter, recover(file));
	}

	@Test public void testKillDuringRollback() throws Exception {
		final Connection connection = startTransaction();
		final List<File> copies = record(connection::rollback);
		assertEquals(mContentBefore, getContent(connection));
		connection.close();
		for(File copy : copies)
			assertEquals(mContentBefore, recover(copy));
		assertTrue("The rollback must consist of several writes: " + copies.size(), copies.size() > 1);
	}

	/** The open transaction must be rolled back at the next start, also if that is killed. */
	@Test public void testKillBeforeCommitAndDuringRecovery() throws Exception {
		final Connection connection = startTransaction();
		final File killed = new File(mTempFolder.getRoot(), "killed.mv.db");
		Files.copy(new File(mTempFolder.getRoot(), "database" + mFileCount + ".mv.db").toPath(), killed.toPath());
		connection.rollback();
		connection.close();
		final Connection[] recovered = new Connection[1];
		final List<File> copiesOfRecovery = record(() -> recovered[0] = open(killed));
		assertEquals(mContentBefore, getContent(recovered[0]));
		recovered[0].close();
		for(File copy : copiesOfRecovery)
			assertEquals(mContentBefore, recover(copy));
		assertTrue("The recovery must consist of several writes: " + copiesOfRecovery.size(), copiesOfRecovery.size() > 1);
	}

	/** WebOfTrust does not use two-phase commits, but this must not change them. */
	@Test public void testPreparedTransaction() throws Exception {
		for(boolean isCommit : new boolean[] { true, false }) {
			final Connection connection = startTransaction();
			execute(connection, "PREPARE COMMIT TEST");
			final File file = new File(mTempFolder.getRoot(), "database" + mFileCount + ".mv.db");
			final File copy = new File(mTempFolder.getRoot(), "prepared" + isCommit + ".mv.db");
			Files.copy(file.toPath(), copy.toPath());
			connection.rollback();
			connection.close();

			for(int i = 0; i < 2; ++i) { // It stays in doubt until it is decided
				final Connection recovered = open(copy);
				assertEquals("TEST IN_DOUBT ", query(recovered, "SELECT TRANSACTION_NAME, TRANSACTION_STATE FROM INFORMATION_SCHEMA.IN_DOUBT"));
				assertEquals(mContentBefore, getContent(recovered));
				if(i == 1)
					execute(recovered, (isCommit ? "COMMIT" : "ROLLBACK") + " TRANSACTION TEST");
				recovered.close();
			}
			assertEquals(isCommit ? mContentAfter : mContentBefore, recover(copy));
		}
	}

	/** After a write error H2 closes the database. This can happen while another thread connects to
	 *  read, which must get the same type of exception as if it had connected a moment later. */
	@Test public void testDatabaseIsClosedWhileConnecting() throws Exception {
		final File file = new File(mTempFolder.getRoot(), "closed.mv.db");
		open(file).close();
		final Driver driver = new Driver() {
			@Override public Connection connect(String url, Properties login) throws SQLException {
				final Connection result = super.connect(url, login);
				InterruptedCommitTest.execute(result, "SHUTDOWN IMMEDIATELY");
				return result;
			}
		};
		assertThrows(SQLException.class,
			() -> InterruptedCommit.connect(driver, getURL(file), getLogin()));
		open(file).close();
	}

}
