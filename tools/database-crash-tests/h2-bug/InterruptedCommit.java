import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

import org.h2.Driver;
import org.h2.store.fs.FileBase;
import org.h2.store.fs.FilePath;
import org.h2.store.fs.FilePathWrapper;

/**
 * H2 2.6.260 loses a part of a transaction if the process is killed during the commit. Only needs h2-2.6.260.jar:
 *
 *     java -Xmx512m -cp h2-2.6.260.jar InterruptedCommit.java
 *
 * The kill is simulated: The file is copied after each write during commit(), and then each copy is opened. A killed process
 * leaves exactly these files. Correct would be 0 or 100000 rows in each of them.
 *
 * The cause: TransactionStore.init() gives such a transaction the status COMMITTED, and endLeftoverTransactions() then calls
 * Transaction.commit() to finish it. But that only calls store.commit() if isActive(previousStatus), which is false for COMMITTED.
 */
public class InterruptedCommit {

	static final Path DIRECTORY = Paths.get("interrupted-commit").toAbsolutePath();

	static volatile boolean isCommitting = false;

	static int copies = 0;

	/** Copies the file after each write. */
	public static class CopyingFilePath extends FilePathWrapper {
		@Override public String getScheme() {
			return "copying";
		}

		@Override public FileChannel open(String mode) throws IOException {
			final FileChannel file = getBase().open(mode);
			return new FileBase() {
				@Override public int write(ByteBuffer source, long position) throws IOException {
					final int result = file.write(source, position);
					if(isCommitting)
						Files.copy(DIRECTORY.resolve("db.mv.db"), DIRECTORY.resolve("copy" + ++copies + ".mv.db"), StandardCopyOption.REPLACE_EXISTING);
					return result;
				}
				@Override public int read(ByteBuffer target, long position) throws IOException { return file.read(target, position); }
				@Override public long size() throws IOException { return file.size(); }
				@Override public FileChannel truncate(long size) throws IOException { file.truncate(size); return this; }
				@Override public void force(boolean metaData) throws IOException { file.force(metaData); }
				@Override public FileLock tryLock(long position, long size, boolean shared) throws IOException { return file.tryLock(position, size, shared); }
				@Override protected void implCloseChannel() throws IOException { file.close(); }
				@Override public int write(ByteBuffer source) { throw new UnsupportedOperationException(); }
				@Override public int read(ByteBuffer target) { throw new UnsupportedOperationException(); }
				@Override public long position() { throw new UnsupportedOperationException(); }
				@Override public FileChannel position(long position) { throw new UnsupportedOperationException(); }
			};
		}
	}

	static Connection open(String url) throws SQLException {
		return new Driver().connect("jdbc:h2:" + url, new Properties());
	}

	public static void main(String[] arguments) throws Exception {
		Files.createDirectories(DIRECTORY);
		Files.deleteIfExists(DIRECTORY.resolve("db.mv.db"));
		FilePath.register(new CopyingFilePath());
		try(Connection connection = open("copying:" + DIRECTORY + "/db;WRITE_DELAY=0");
				Statement statement = connection.createStatement()) {
			statement.execute("CREATE TABLE T(ID BIGINT PRIMARY KEY, TEXT VARCHAR)");
			connection.setAutoCommit(false);
			statement.execute("INSERT INTO T SELECT X, REPEAT('a', 200) FROM SYSTEM_RANGE(1, 100000)");
			isCommitting = true;
			connection.commit();
			isCommitting = false;
		}
		for(int i = 1; i <= copies; ++i) {
			try(Connection connection = open(DIRECTORY + "/copy" + i);
					ResultSet result = connection.createStatement().executeQuery("SELECT COUNT(*) FROM T")) {
				result.next();
				System.out.println("Killed after write " + i + " of the commit: " + result.getInt(1) + " rows");
			}
			Files.delete(DIRECTORY.resolve("copy" + i + ".mv.db"));
		}
		Files.delete(DIRECTORY.resolve("db.mv.db"));
		Files.delete(DIRECTORY);
	}
}
