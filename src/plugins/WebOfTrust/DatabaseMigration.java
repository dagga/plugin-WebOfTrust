/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Properties;
import java.util.function.Consumer;

import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.DatabaseListener;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.database.h2.H2BulkCopy;
import plugins.WebOfTrust.database.h2.H2Database;
import freenet.support.HexUtil;
import freenet.support.Logger;
import freenet.support.SizeUtil;

/**
 * Replaces the db4o database of older versions of WebOfTrust by a {@link H2Database}.
 *
 * The code which opens the database at startup must do this:
 * <ol>
 * <li>If {@link #isCopyNeeded(File, File)} returns false, open the {@link H2Database} with the
 *     file {@link #getFile(File)}. It is created if there was no database.</li>
 * <li>Otherwise open the db4o database. If its format is older than
 *     {@link WebOfTrust#DATABASE_FORMAT_VERSION}, use and upgrade it as before. It is copied at the
 *     next start then: The code which upgrades old formats needs db4o.</li>
 * <li>Otherwise call {@link #copy(Database, File, File)}, which also closes the db4o database. Then
 *     open the {@link H2Database} if {@link Result#isSuccessful()}, or else open the db4o database
 *     again and use it. Copying is tried again at the next start.</li>
 * </ol>
 *
 * <b>Killing the node, or a power failure, is harmless at any time:</b> The copy has a temporary name
 * until it is complete, was compared with the original, and is on the disk. Without the final name
 * it is ignored, and replaced at the next start.
 *
 * <b>The db4o file is neither changed nor deleted by this class</b>, so users can go back to an
 * older version of WebOfTrust. If they do, that version changes the db4o file, but not the H2 one.
 * So when they use the current version again there are two databases with different content, which
 * cannot be merged. To notice that, a small file next to the copy contains a {@link Fingerprint} of
 * the db4o file at the time when it was copied. The rule is: <b>WebOfTrust continues with the
 * database which was used most recently, and the other one is kept.</b> If it is the db4o one it is
 * copied again, and the previous H2 file gets another name, see
 * {@link #REPLACED_FILE_EXTENSION}. It is never overwritten or deleted, as it can contain own
 * identities and trust values which the db4o file does not contain.
 */
final class DatabaseMigration {

	private static final String DB4O_FILE_EXTENSION = ".db4o";

	/** {@link WebOfTrust} renames the db4o file to this while it defragments it. So if only this file
	 *  exists the node was killed meanwhile, and opening the db4o database will restore it. */
	private static final String DB4O_DEFRAGMENTATION_BACKUP_EXTENSION = ".backup";

	/** Is prepended to the name of the {@link H2Database} while it is being created. */
	static final String INCOMPLETE_FILE_PREFIX = "incomplete-";

	/** Is appended to the name of the {@link H2Database}, for the file with the
	 *  {@link Fingerprint}. */
	static final String FINGERPRINT_FILE_EXTENSION = ".copied-from";

	/** Is appended to the name of a {@link H2Database} which was replaced by a new copy, and
	 *  then "-2", "-3", ... if there is such a file already. */
	static final String REPLACED_FILE_EXTENSION = ".replaced";

	/** Added to twice the size of the db4o file to get {@link #getNeededDiskSpace(File)}. */
	private static final long ADDITIONAL_DISK_SPACE = 32 * 1024 * 1024;

	private static final long PROGRESS_LOG_INTERVAL = 10 * 1000;


	/** The result of {@link #copy(Database, File, File)}. */
	static final class Result {

		private final int mObjectCount;

		private final File mReplacedFile;

		private final Throwable mError;

		private Result(int objectCount, File replacedFile, Throwable error) {
			mObjectCount = objectCount;
			mReplacedFile = replacedFile;
			mError = error;
		}

		/** @return True if the {@link H2Database} must be used now, false if the db4o database must
		 *      be opened again and used. */
		boolean isSuccessful() {
			return mError == null;
		}

		/** @return The number of the copied objects, 0 if copying failed. */
		int getObjectCount() {
			return mObjectCount;
		}

		/** @return The new name of the previous {@link H2Database}, null if there was none or if
		 *      copying failed. The user should be told about it, see {@link DatabaseMigration}. */
		File getReplacedFile() {
			return mReplacedFile;
		}

		/** @return Why copying failed, null if it did not. */
		Throwable getError() {
			return mError;
		}
	}


	/** @return The file of the {@link H2Database} which replaces the given db4o file. */
	static File getFile(File db4oFile) {
		final String name = db4oFile.getName();
		final String nameWithoutExtension = name.endsWith(DB4O_FILE_EXTENSION)
			? name.substring(0, name.length() - DB4O_FILE_EXTENSION.length()) : name;
		return new File(db4oFile.getAbsoluteFile().getParentFile(),
			nameWithoutExtension + H2Database.FILE_EXTENSION);
	}

	/**
	 * Decides which database is used, see {@link DatabaseMigration}. Does not change any file. The
	 * databases must be closed.
	 *
	 * @param db4oFile The database of older versions of WebOfTrust. It does not have to exist.
	 * @param file The file of the {@link H2Database}. It does not have to exist.
	 * @return True if the db4o database must be opened, and copied if it has the current format.
	 *     False if the {@link H2Database} must be opened.
	 */
	static boolean isCopyNeeded(File db4oFile, File file) {
		final File existingDb4oFile = getExistingDb4oFile(db4oFile);
		if(existingDb4oFile == null)
			return false;
		if(!file.exists())
			return true;

		try {
			if(Fingerprint.isSame(getFingerprintFile(file), existingDb4oFile))
				return false;
		} catch(IOException | IllegalArgumentException e) { // The latter if the fingerprint is damaged
			Logger.error(DatabaseMigration.class, "Cannot check whether an older version of WebOfTrust "
				+ "changed this file, not using it: " + existingDb4oFile, e);
			return false;
		}

		if(existingDb4oFile.lastModified() > file.lastModified()) {
			Logger.warning(DatabaseMigration.class, "An older version of WebOfTrust was used after "
				+ file + " was, so continuing with its database: " + existingDb4oFile);
			return true;
		}
		Logger.warning(DatabaseMigration.class, "Not using " + existingDb4oFile + ", it is older than "
			+ file + " but not the file from which that was copied. To use it nevertheless, stop "
			+ "Freenet and move " + file + " away.");
		return false;
	}

	/** @return Null if there is no db4o database. */
	private static File getExistingDb4oFile(File db4oFile) {
		if(db4oFile.length() > 0) // 0 if it does not exist
			return db4oFile;
		final File backup = new File(db4oFile.getPath() + DB4O_DEFRAGMENTATION_BACKUP_EXTENSION);
		return backup.length() > 0 ? backup : null;
	}

	/**
	 * Copies all objects, then opens the copy again and compares each field of each object with the
	 * original. The IDs of the objects stay the same, and thus also the order of query results which
	 * are not sorted by something else.
	 * Only holds a few objects in memory at once. Logs the progress.
	 *
	 * @param db4o The opened db4o database, of the current format. <b>Is always closed</b>, also
	 *     because db4o itself closes it after some errors. Its uncommitted changes are lost. Must not
	 *     be opened read-only: db4o then returns null for all enums. Copying fails in this case.
	 * @param db4oFile The file of db4o.
	 * @param file The file of the {@link H2Database}, see {@link #getFile(File)}. If it exists it is
	 *     renamed, see {@link Result#getReplacedFile()}.
	 * @return Never null. If copying failed nothing was changed.
	 */
	static Result copy(Database db4o, File db4oFile, File file) {
		final long startTime = System.currentTimeMillis();
		Logger.normal(DatabaseMigration.class, "Replacing the db4o database: Copying " + db4oFile
			+ " (" + SizeUtil.formatSize(db4oFile.length()) + ") to " + file);

		final File incompleteFile = new File(file.getAbsoluteFile().getParentFile(),
			INCOMPLETE_FILE_PREFIX + file.getName());
		try {
			final int objectCount;
			try {
				Files.deleteIfExists(incompleteFile.toPath());
				checkFreeDiskSpace(db4oFile, incompleteFile.getParentFile());
				objectCount = H2BulkCopy.copy(new ProgressLogger(db4o), db4oFile, incompleteFile,
					PersistentClasses.CLASSES);
			} finally {
				// Before the fingerprint is computed: Closing it changes the file.
				db4o.close();
			}
			final File fingerprintFile = getFingerprintFile(file);
			final File newFingerprintFile = new File(fingerprintFile.getPath() + ".new");
			Fingerprint.of(db4oFile).write(newFingerprintFile);

			// The order matters if the node is killed: The new fingerprint must not exist together with
			// the previous database, as that would then be used.
			final File replacedFile = file.exists() ? renameReplacedFile(file) : null;
			moveDurably(newFingerprintFile, fingerprintFile);
			moveDurably(incompleteFile, file);

			if(replacedFile != null) {
				Logger.warning(DatabaseMigration.class, "The database which an older version of WebOfTrust "
					+ "used replaced the one of this version. That was kept, it contains the changes which "
					+ "were made with this version: " + replacedFile);
			}
			Logger.normal(DatabaseMigration.class, "Replaced the db4o database: Copied " + objectCount
				+ " objects in " + (System.currentTimeMillis() - startTime) + " ms, size: "
				+ SizeUtil.formatSize(file.length()) + ". The old file is not used anymore: " + db4oFile);
			return new Result(objectCount, replacedFile, null);
		} catch(Exception | Error e) {
			// Also Error: It may be an OutOfMemoryError, and WebOfTrust can continue with db4o.
			if(incompleteFile.exists() && !incompleteFile.delete()) // The disk may be full
				Logger.error(DatabaseMigration.class, "Cannot delete " + incompleteFile);
			Logger.error(DatabaseMigration.class, "Replacing the db4o database failed, continuing to use it. "
				+ "Trying again at the next start.", e);
			return new Result(0, null, e);
		}
	}

	/** Not checking this would be safe, but copying could take a long time before it fails. And
	 *  meanwhile other programs could fail because of the full disk. */
	private static void checkFreeDiskSpace(File db4oFile, File directory) throws IOException {
		final long needed = getNeededDiskSpace(db4oFile);
		final long available = directory.getUsableSpace();
		if(available > 0 && available < needed) { // 0 if it is unknown
			throw new IOException("Not enough free disk space in " + directory + ": needed: "
				+ SizeUtil.formatSize(needed) + "; available: " + SizeUtil.formatSize(available));
		}
	}

	/**
	 * @return More than what copying the database temporarily uses: The file with unused space, and the
	 *     smaller file which replaces it. Each is smaller than the one of db4o. The minimum is for small databases: An empty {@link H2Database} is larger than an
	 *     empty one of db4o. */
	static long getNeededDiskSpace(File db4oFile) {
		return 2 * db4oFile.length() + ADDITIONAL_DISK_SPACE;
	}

	private static File renameReplacedFile(File file) throws IOException {
		File target = new File(file.getPath() + REPLACED_FILE_EXTENSION);
		for(int i = 2; target.exists(); ++i)
			target = new File(file.getPath() + REPLACED_FILE_EXTENSION + "-" + i);
		Files.move(file.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
		return target;
	}

	private static File getFingerprintFile(File file) {
		return new File(file.getPath() + FINGERPRINT_FILE_EXTENSION);
	}

	/** Ensures that a power failure cannot leave the new name without the complete content, and that the new name is on the disk, too. */
	private static void moveDurably(File source, File target) throws IOException {
		final FileChannel content = FileChannel.open(source.toPath(), StandardOpenOption.WRITE);
		try {
			content.force(true);
		} finally {
			content.close();
		}
		Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
		try {
			final FileChannel directory = FileChannel.open(target.getAbsoluteFile().getParentFile().toPath(),
				StandardOpenOption.READ);
			try {
				directory.force(true);
			} finally {
				directory.close();
			}
		} catch(IOException e) {
			// Windows does not support this. Without it, a power failure can undo the renaming.
			Logger.minor(DatabaseMigration.class, "Cannot force the directory to the disk", e);
		}
	}

	private DatabaseMigration() { }


	/**
	 * What the db4o file was like when it was copied. Every older version of WebOfTrust changes the
	 * file and thus also its date, already when it opens it. If only the date is different then the
	 * file was moved or restored without keeping its date, so the hash is compared.
	 */
	private static final class Fingerprint {

		private static final String LENGTH = "Length";

		private static final String LAST_MODIFIED = "LastModified";

		private static final String HASH = "SHA-256";

		private static final String COMMENT = "The db4o database from which WebOfTrust copied its current "
			+ "database. Is needed to notice if an older version of WebOfTrust changes it.";

		private final Properties mProperties = new Properties();

		private Fingerprint() { }

		static Fingerprint of(File db4oFile) throws IOException {
			final Fingerprint result = new Fingerprint();
			result.mProperties.setProperty(LENGTH, Long.toString(db4oFile.length()));
			result.mProperties.setProperty(LAST_MODIFIED, Long.toString(db4oFile.lastModified()));
			result.mProperties.setProperty(HASH, getHash(db4oFile));
			return result;
		}

		/** @return True if the given db4o file is the one whose fingerprint was written. */
		static boolean isSame(File fingerprintFile, File db4oFile) throws IOException {
			if(!fingerprintFile.exists())
				return false;

			final Properties written = new Properties();
			final InputStream in = new FileInputStream(fingerprintFile);
			try {
				written.load(in);
			} finally {
				in.close();
			}
			return Long.toString(db4oFile.length()).equals(written.getProperty(LENGTH))
				&& (Long.toString(db4oFile.lastModified()).equals(written.getProperty(LAST_MODIFIED))
					|| getHash(db4oFile).equals(written.getProperty(HASH)));
		}

		/** Does not force it to the disk, {@link #moveDurably(File, File)} does. */
		void write(File file) throws IOException {
			final FileOutputStream out = new FileOutputStream(file);
			try {
				mProperties.store(out, COMMENT);
			} finally {
				out.close();
			}
		}

		private static String getHash(File file) throws IOException {
			final MessageDigest digest;
			try {
				digest = MessageDigest.getInstance("SHA-256");
			} catch(NoSuchAlgorithmException e) {
				throw new RuntimeException(e); // Every implementation of Java must support it.
			}
			final InputStream in = new FileInputStream(file);
			try {
				final byte[] buffer = new byte[64 * 1024];
				int length;
				while((length = in.read(buffer)) > 0)
					digest.update(buffer, 0, length);
			} finally {
				in.close();
			}
			return HexUtil.bytesToHex(digest.digest());
		}
	}


	/**
	 * Passes everything to the db4o database, and logs how much of it was read already.
	 * {@link H2Database#copyFrom(Database)} activates each object twice: To copy it, and to compare
	 * it with the copy.
	 */
	private static final class ProgressLogger implements Database {

		private final Database mSource;

		private final int mObjectCount;

		private int mActivatedObjects = 0;

		private long mLastLogTime = System.currentTimeMillis();

		ProgressLogger(Database source) {
			mSource = source;
			final Query query = source.query();
			query.constrain(Persistent.class);
			mObjectCount = query.execute().size();
		}

		@Override public void activate(Object object, int depth) {
			mSource.activate(object, depth);

			if(!(object instanceof Persistent)) // The collections in the fields
				return;
			++mActivatedObjects;
			final long time = System.currentTimeMillis();
			if(time - mLastLogTime < PROGRESS_LOG_INTERVAL)
				return;
			mLastLogTime = time;
			final boolean isCopied = mActivatedObjects > mObjectCount;
			Logger.normal(DatabaseMigration.class, (isCopied ? "Compared " : "Copied ")
				+ (isCopied ? mActivatedObjects - mObjectCount : mActivatedObjects) + " of "
				+ mObjectCount + " objects...");
		}

		@Override public void refresh(Object object) {
			mSource.refresh(object);
		}

		@Override public Query query() {
			return mSource.query();
		}

		@Override public void readFields(Class<? extends Persistent> type, Consumer<Object[]> reader,
				String... fields) {
			mSource.readFields(type, reader, fields);
		}

		@Override public void store(Object object) {
			mSource.store(object);
		}

		@Override public void storeCollection(Object collection, int depth) {
			mSource.storeCollection(collection, depth);
		}

		@Override public void delete(Object object) {
			mSource.delete(object);
		}

		@Override public void deleteCollection(Object collection) {
			mSource.deleteCollection(collection);
		}

		@Override public boolean isStored(Object object) {
			return mSource.isStored(object);
		}

		@Override public long getID(Object object) {
			return mSource.getID(object);
		}

		@Override public void commit() {
			mSource.commit();
		}

		@Override public void rollback() {
			mSource.rollback();
		}

		@Override public void purge() {
			mSource.purge();
		}

		@Override public void close() {
			mSource.close();
		}

		@Override public boolean isClosed() {
			return mSource.isClosed();
		}

		@Override public boolean isDatabaseFailure(Throwable error) {
			return mSource.isDatabaseFailure(error);
		}

		@Override public void addListener(DatabaseListener listener) {
			mSource.addListener(listener);
		}
	}

}
