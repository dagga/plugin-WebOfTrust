/* This code is part of WoT, a plugin for Freenet. It is distributed 
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Date;

import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.util.CurrentTimeUTC;

import com.db4o.Db4o;
import com.db4o.defragment.Defragment;
import com.db4o.defragment.DefragmentConfig;
import com.db4o.ext.ExtObjectContainer;

import freenet.keys.FreenetURI;
import freenet.support.Logger;
import freenet.support.SizeUtil;
import freenet.support.io.FileUtil;

/**
 * Opens the file of a {@link Db4oDatabase}. Before that, checks its format version, copies it to a
 * backup if {@link Db4oDatabaseUpgrade} will upgrade it, and defragments it.
 *
 * Not synchronized: Must only be used by one thread, while the database is not open. */
final class Db4oDatabaseFile {

	/**
	 * The oldest database format version which {@link #open(WebOfTrust, File, boolean)} accepts. It
	 * refuses existing databases of older formats before writing anything to them, see
	 * {@link #getTooOldDatabaseFormatMessage(int, File)}.
	 * 
	 * 1 is the first format. The upgrade code of the formats 1 to 3 was removed, see
	 * https://bugs.freenetproject.org/view.php?id=6129: The one of format 3 deleted all
	 * {@link FreenetURI} objects which were not referenced by the classes which existed in 2013,
	 * which is dangerous for any newer code. Release build0021 can still upgrade them to format 7.
	 * Databases of an older format than {@link WebOfTrust#DATABASE_FORMAT_VERSION} are copied to a backup
	 * file before being upgraded, see {@link #backupDatabaseBeforeUpgrade(File, int)}. */
	static final int OLDEST_UPGRADEABLE_DATABASE_FORMAT_VERSION = 4;

	/**
	 * Before {@link Db4oDatabaseUpgrade} upgrades a database of an older format,
	 * {@link #open(WebOfTrust, File, boolean)} copies the database file to a file of the same name
	 * plus this suffix plus the old format version, e.g. "WebOfTrust.db4o.backup-format7", see
	 * {@link #backupDatabaseBeforeUpgrade(File, int)}.
	 * 
	 * ATTENTION: The name must differ from the ".backup" file of
	 * {@link #defragment(WebOfTrust, File)}, which deletes it after a successful defragmentation. */
	static final String DATABASE_UPGRADE_BACKUP_SUFFIX = ".backup-format";

	/**
	 * {@link #backupDatabaseBeforeUpgrade(File, int)} never overwrites an existing backup, it
	 * appends "-2", "-3", etc. to the name instead. It refuses to create more than this number
	 * of backups of the same format version, which would e.g. happen if the upgrade failed at
	 * every startup: Each backup is as large as the database. */
	static final int DATABASE_UPGRADE_BACKUP_MAX_COUNT = 10;

	/**
	 * The Java heap which the upgrade of a database to format 8 needs, besides
	 * {@link #UPGRADE_HEAP_PER_TRUST} per {@link Trust}: upgradeDatabaseFormatVersion7() changes
	 * all Trusts in a single transaction, so they all stay in memory until it commits.
	 * {@link #open(WebOfTrust, File, boolean)} refuses to upgrade if the heap is smaller than that,
	 * see {@link #checkHeapForUpgrade(long, long, int)}: Running out of memory during the upgrade
	 * also broke other parts of the node, e.g. FProxy, and every restart would try again.
	 *
	 * Measured in a node on a database of 21146 identities and 369136 Trusts (GitHub issue #7):
	 * With -Xmx512m, i.e. a {@link Runtime#maxMemory()} of 494 MiB, the upgrade succeeded and
	 * the live heap reached 405 MiB. With -Xmx384m it ran out of memory. The values here require
	 * 451 MiB for that database. */
	static final long UPGRADE_HEAP_BASE = 64L * 1024 * 1024;

	/** @see #UPGRADE_HEAP_BASE */
	static final long UPGRADE_HEAP_PER_TRUST = 1100;

	/**
	 * For unit tests only: If this system property is set, {@link #checkHeapForUpgrade(long,
	 * long, int)} uses its value as the maximal heap instead of {@link Runtime#maxMemory()}.
	 * A system property because the tests load WoT from its JAR, with a class loader of its own. */
	static final String UPGRADE_MAX_HEAP_TEST_PROPERTY = "WOT_test_upgradeMaxHeap";

	private Db4oDatabaseFile() { }

	/**
	 * Opens the database, creates it if the file does not exist.
	 *
	 * If the database is of an older format than {@link WebOfTrust#DATABASE_FORMAT_VERSION}, i.e. if
	 * {@link Db4oDatabaseUpgrade} will upgrade it, it is first copied to a backup file by
	 * {@link #backupDatabaseBeforeUpgrade(File, int)}: The upgrade only works in one direction,
	 * older versions of WoT refuse an upgraded database. The copy is taken before anything opens
	 * the database for writing. If it fails, this throws without having modified the database.
	 *
	 * @param wot Must not have opened its database yet.
	 * @param mayUpgrade
	 *     If false, databases of an older format are refused without modifying them, and without
	 *     a backup. For the unit test constructor {@link WebOfTrust#WebOfTrust(String)}, which cannot
	 *     upgrade them as {@link Db4oDatabaseUpgrade} needs the subsystems which it doesn't create.
	 */
	static Db4oDatabase open(WebOfTrust wot, File file, boolean mayUpgrade) {
		Logger.normal(Db4oDatabaseFile.class, "Opening database using db4o " + Db4o.version());
		
		// Opens the database read-only, so it is safe to call before the below checks.
		final int formatVersion = peekFormatVersion(wot, file);
		
		if(formatVersion > WebOfTrust.DATABASE_FORMAT_VERSION) {
			throw new RuntimeException(
			    "The format of your WoT database is newer than the WoT plugin you tried to load. "
			  + "Please upgrade to the latest version of the WoT plugin!");
		}
		
		// -1 means that the database doesn't exist yet or contains no Configuration, so it will
		// be created with the current format.
		if(formatVersion != -1 && formatVersion < OLDEST_UPGRADEABLE_DATABASE_FORMAT_VERSION) {
			throw new UnsupportedOperationException(
				getTooOldDatabaseFormatMessage(formatVersion, file));
		}
		
		if(formatVersion != -1 && formatVersion < WebOfTrust.DATABASE_FORMAT_VERSION) {
			if(!mayUpgrade) {
				throw new UnsupportedOperationException(
				    "The format version of the WoT database is " + formatVersion + ", expected: "
				  + WebOfTrust.DATABASE_FORMAT_VERSION + ". The unit test constructor does not "
				  + "upgrade databases, the database was not changed: " + file);
			}

			// Before the backup: Otherwise each refused attempt would leave one behind.
			checkHeapForUpgrade(peekTrustCount(file),
				Long.getLong(UPGRADE_MAX_HEAP_TEST_PROPERTY, Runtime.getRuntime().maxMemory()),
				formatVersion);

			try {
				File backup = backupDatabaseBeforeUpgrade(file, formatVersion);
				Logger.warning(Db4oDatabaseFile.class, "Your WoT database will now be upgraded from format version "
				    + formatVersion + " to " + WebOfTrust.DATABASE_FORMAT_VERSION + ". Older "
				    + "versions of WoT cannot use the upgraded database. A copy of the database "
				    + "before the upgrade was stored in: " + backup.getAbsolutePath());
			} catch(IOException e) {
				throw new RuntimeException(
				    "The format version of your WoT database is " + formatVersion + " and must "
				  + "be upgraded to " + WebOfTrust.DATABASE_FORMAT_VERSION + ". Before that, "
				  + "WoT copies the database file, but copying failed: " + e.getMessage()
				  + " The database was not changed. Please make sure there is enough free disk "
				  + "space and that the directory is writable: " + file.getParentFile(), e);
			}
		}
		
		try {
			defragment(wot, file);
		} catch (IOException e) {
			throw new RuntimeException(e);
		}

		return new Db4oDatabase(openContainer(file, false));
	}

	/** @return The Java heap which upgrading a database with the given number of {@link Trust}s
	 *      to format 8 needs, see {@link #UPGRADE_HEAP_BASE}. */
	static long getHeapNeededForUpgrade(long trustCount) {
		return UPGRADE_HEAP_BASE + trustCount * UPGRADE_HEAP_PER_TRUST;
	}

	/**
	 * Refuses to upgrade a database with the given number of {@link Trust}s if the given maximal
	 * Java heap is smaller than {@link #getHeapNeededForUpgrade(long)}.
	 *
	 * @param maxHeap {@link Runtime#maxMemory()}, {@link Long#MAX_VALUE} if there is no limit.
	 * @throws UnsupportedOperationException With a message for the user, which the node shows as
	 *     the reason why the plugin could not be loaded. */
	static void checkHeapForUpgrade(long trustCount, long maxHeap, int formatVersion) {
		final long needed = getHeapNeededForUpgrade(trustCount);
		if(maxHeap >= needed)
			return;

		final long mebibyte = 1024 * 1024;
		// Runtime.maxMemory() is smaller than -Xmx, e.g. 494 MiB for -Xmx512m, so this asks for
		// some more, rounded up to a multiple of 128 MiB.
		final long recommended = ((needed * 11 / 10) / (128 * mebibyte) + 1) * 128;
		throw new UnsupportedOperationException(
			"The format version of your WoT database is " + formatVersion + " and must be "
		  + "upgraded to " + WebOfTrust.DATABASE_FORMAT_VERSION + ", but Java may not use enough memory for "
		  + "that: The database contains " + trustCount + " trust values, the upgrade needs about "
		  + (needed / mebibyte) + " MiB of memory, the maximum is " + (maxHeap / mebibyte)
		  + " MiB. The database was not changed. Please allow Freenet to use at least "
		  + recommended + " MiB of memory and restart it: In the file wrapper.conf in the "
		  + "Freenet directory, set wrapper.java.maxmemory=" + recommended + ".");
	}

	/**
	 * @return The message with which {@link #open(WebOfTrust, File, boolean)} refuses a database of
	 *     a format older than {@link #OLDEST_UPGRADEABLE_DATABASE_FORMAT_VERSION}. The node shows
	 *     it to the user as the reason why the plugin could not be loaded. */
	static String getTooOldDatabaseFormatMessage(int formatVersion, File file) {
		return "The format version of your WoT database is " + formatVersion + ". It is too old: "
			+ "This version of the WoT plugin can only upgrade format version "
			+ OLDEST_UPGRADEABLE_DATABASE_FORMAT_VERSION + " and newer. The database was not "
			+ "changed. To keep your identities and trust values, load WoT 0.4.5 build0021 "
			+ "once, which upgrades the database to format version 7, then load this version. "
			+ "Or move the database file away to start with a new database: " + file;
	}

	/**
	 * Copies the given database file to a new backup file next to it, before
	 * {@link Db4oDatabaseUpgrade} upgrades the database from the given old format version.
	 * The name of the backup is the name of the database file plus
	 * {@link #DATABASE_UPGRADE_BACKUP_SUFFIX} plus the format version, e.g.
	 * "WebOfTrust.db4o.backup-format7". An existing file is never overwritten: If the name is
	 * taken, e.g. by the backup of a previous attempt to upgrade, "-2", "-3", ... is appended,
	 * up to {@link #DATABASE_UPGRADE_BACKUP_MAX_COUNT}.
	 *
	 * The copy is first written to a temporary file in the same directory, flushed to disk,
	 * compared against the database file, and only then renamed to the name of the backup. If
	 * anything fails the temporary file is deleted, so no partial backup is left behind.
	 * The database file is only read, never modified.
	 *
	 * ATTENTION: The database must not be open for writing while this runs, also not by db4o's
	 * read-only {@link #peekFormatVersion(WebOfTrust, File)}, which closes it before returning.
	 *
	 * @return The backup file.
	 * @throws IOException If the copy could not be created, e.g. because the disk is full, the
	 *     directory is not writable, or all names of backups are taken. */
	static File backupDatabaseBeforeUpgrade(File databaseFile, int formatVersion)
			throws IOException {

		final File directory = databaseFile.getAbsoluteFile().getParentFile();
		final String backupName
			= databaseFile.getName() + DATABASE_UPGRADE_BACKUP_SUFFIX + formatVersion;

		if(!databaseFile.isFile())
			throw new IOException("Database file does not exist: " + databaseFile);

		final long length = databaseFile.length();

		// Not necessary as writing would fail anyway, but gives a clearer error message.
		final long usableSpace = directory.getUsableSpace();
		if(usableSpace > 0 && usableSpace < length) {
			throw new IOException("Not enough free disk space for a copy of the database: "
				+ "needed: " + length + " bytes; available: " + usableSpace + " bytes.");
		}

		File temporary = null;
		try {
			temporary = File.createTempFile(backupName + "-", ".tmp", directory);

			final byte[] databaseHash = copyAndHash(databaseFile, temporary);

			// Paranoid check: Read the copy back from the disk and compare it.
			if(temporary.length() != length || !Arrays.equals(databaseHash, hash(temporary)))
				throw new IOException("The copy differs from the database file: " + temporary);

			for(int i = 1; i <= DATABASE_UPGRADE_BACKUP_MAX_COUNT; ++i) {
				final File backup = new File(directory, i == 1 ? backupName : backupName + "-" + i);
				if(backup.exists())
					continue;

				try {
					// Without REPLACE_EXISTING this refuses to overwrite a file which was created
					// in the meantime.
					Files.move(temporary.toPath(), backup.toPath());
				} catch(FileAlreadyExistsException e) {
					continue;
				}
				temporary = null;
				return backup;
			}

			throw new IOException("Too many backups of the database exist already: "
				+ new File(directory, backupName) + " and the files with the suffixes -2 to -"
				+ DATABASE_UPGRADE_BACKUP_MAX_COUNT + ". Please move them away.");
		} finally {
			if(temporary != null && temporary.exists() && !temporary.delete()) {
				Logger.error(Db4oDatabaseFile.class,
					"Cannot delete temporary copy of the database: " + temporary);
			}
		}
	}

	/**
	 * Copies source to target and flushes target to the disk.
	 * @return The SHA-256 hash of the copied data. */
	private static byte[] copyAndHash(File source, File target) throws IOException {
		final MessageDigest digest = newSHA256();
		final FileInputStream in = new FileInputStream(source);
		try {
			final FileOutputStream out = new FileOutputStream(target);
			try {
				final byte[] buffer = new byte[64 * 1024];
				int read;
				while((read = in.read(buffer)) > 0) {
					digest.update(buffer, 0, read);
					out.write(buffer, 0, read);
				}
				out.flush();
				out.getFD().sync();
			} finally {
				out.close();
			}
		} finally {
			in.close();
		}
		return digest.digest();
	}

	/** @return The SHA-256 hash of the content of the given file. */
	private static byte[] hash(File file) throws IOException {
		final MessageDigest digest = newSHA256();
		final FileInputStream in = new FileInputStream(file);
		try {
			final byte[] buffer = new byte[64 * 1024];
			int read;
			while((read = in.read(buffer)) > 0)
				digest.update(buffer, 0, read);
		} finally {
			in.close();
		}
		return digest.digest();
	}

	private static MessageDigest newSHA256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch(NoSuchAlgorithmException e) {
			// Every implementation of Java must support SHA-256.
			throw new RuntimeException(e);
		}
	}
	

	private static void restoreBackup(File databaseFile, File backupFile) throws IOException {
		Logger.warning(Db4oDatabaseFile.class, "Trying to restore database backup: " + backupFile.getAbsolutePath());
		
		if(backupFile.exists()) {
			try {
				FileUtil.secureDelete(databaseFile);
			} catch(IOException e) {
				Logger.warning(Db4oDatabaseFile.class, "Deleting of the database failed: " + databaseFile.getAbsolutePath());
			}
			
			if(backupFile.renameTo(databaseFile)) {
				Logger.warning(Db4oDatabaseFile.class, "Backup restored!");
			} else {
				throw new IOException("Unable to rename backup file back to database file: " + databaseFile.getAbsolutePath());
			}

		} else {
			throw new IOException("Cannot restore backup, it does not exist!");
		}
	}

	private static void defragment(WebOfTrust wot, File databaseFile) throws IOException {
		Logger.normal(Db4oDatabaseFile.class, "Defragmenting database ...");
		
		if(wot.getPluginRespirator() == null) {
			Logger.normal(Db4oDatabaseFile.class, "No PluginRespirator found, probably running as unit test, not defragmenting.");
			return;
		}
		

		final File backupFile = new File(databaseFile.getAbsolutePath() + ".backup");
		
		if(backupFile.exists()) {
			if(!databaseFile.exists() || databaseFile.length() == 0) {
				Logger.warning(Db4oDatabaseFile.class, "Backup file exists while main database file does not or is empty, maybe the node was shot during defrag. Restoring backup...");
				restoreBackup(databaseFile, backupFile);			
			} else {
				Logger.error(Db4oDatabaseFile.class, "Not defragmenting database: Backup AND main database exist, maybe the node was shot during defrag: " + backupFile.getAbsolutePath());
				return;
			}
		}	
		
		// Open it first, because defrag will throw if it needs to upgrade the file.
		{
			// Db4o will throw during defragmentation if new fields were added to classes and we didn't initialize their values on existing
			// objects before defragmenting. So we just don't defragment if the database format version has changed.
			final boolean canDefragment = peekFormatVersion(wot, databaseFile) == WebOfTrust.DATABASE_FORMAT_VERSION;

			if(!canDefragment) {
				Logger.normal(Db4oDatabaseFile.class, "Not defragmenting, database format version changed!");
				return;
			}
			
			final ExtObjectContainer database = openContainer(databaseFile, false);

			// Check whether the minimal delay between defragmentations is expired
			// TODO: Code quality: Only update last defrag date if defragmentation actually succeeds
			boolean mayDefrag = tryUpdateLastDefragDate(wot, new Db4oDatabase(database));
			
			while(!database.close());

			if(!mayDefrag) {
				Logger.normal(Db4oDatabaseFile.class, "Not defragmenting, minimal delay not expired.");
				return;
			}
			
			if(!databaseFile.exists()) {
				Logger.error(Db4oDatabaseFile.class, "Database file does not exist after openFile: " + databaseFile.getAbsolutePath());
				return;
			}
		}

		final File tmpFile = new File(databaseFile.getAbsolutePath() + ".temp");
		FileUtil.secureDelete(tmpFile);

		/* As opposed to the default, BTreeIDMapping uses an on-disk file instead of in-memory for mapping IDs. 
		/* Reduces memory usage during defragmentation while being slower.
		/* However as of db4o 7.4.63.11890, it is bugged and prevents defragmentation from succeeding for my database, so we don't use it for now. */
		final DefragmentConfig config = new DefragmentConfig(databaseFile.getAbsolutePath(), 
																backupFile.getAbsolutePath()
															//	,new BTreeIDMapping(tmpFile.getAbsolutePath())
															);
		
		/* Delete classes which are not known to the classloader anymore - We do NOT do this because:
		/* - It is buggy and causes exceptions often as of db4o 7.4.63.11890
		/* - WOT has always had proper database upgrade code (class Db4oDatabaseUpgrade) and does not rely on automatic schema evolution.
		/*   If we need to get rid of certain objects we should do it in the database upgrade code, */
		// config.storedClassFilter(new AvailableClassFilter());
		
		config.db4oConfig(Db4oDatabase.getNewConfiguration(false));
		
		try {
			Defragment.defrag(config);
		} catch (Exception e) {
			Logger.error(Db4oDatabaseFile.class, "Defragment failed", e);
			
			try {
				restoreBackup(databaseFile, backupFile);
				return;
			} catch(IOException e2) {
				Logger.error(Db4oDatabaseFile.class, "Unable to restore backup", e2);
				throw new IOException(e);
			}
		}

		final long oldSize = backupFile.length();
		final long newSize = databaseFile.length();

		if(newSize <= 0) {
			Logger.error(Db4oDatabaseFile.class, "Defrag produced an empty file! Trying to restore old database file...");
			
			databaseFile.delete();
			try {
				restoreBackup(databaseFile, backupFile);
			} catch(IOException e2) {
				Logger.error(Db4oDatabaseFile.class, "Unable to restore backup", e2);
				throw new IOException(e2);
			}
		} else {
			final double change = 100.0 * (((double)(oldSize - newSize)) / ((double)oldSize));
			FileUtil.secureDelete(tmpFile);
			FileUtil.secureDelete(backupFile);
			Logger.normal(Db4oDatabaseFile.class, "Defragment completed. "+SizeUtil.formatSize(oldSize)+" ("+oldSize+") -> "
					+SizeUtil.formatSize(newSize)+" ("+newSize+") ("+(int)change+"% shrink)");
		}

	}

	

	/** Does not check, upgrade or defragment the database. */
	static ExtObjectContainer openContainer(File file, boolean readOnly) {
		return Db4o.openFile(
			Db4oDatabase.getNewConfiguration(readOnly), file.getAbsolutePath()).ext();
	}

	/** @return The result of a query for all objects of the class, whose transient fields are not
	 *      initialized. */
	private static <T> ObjectSet<T> getAll(Db4oDatabase database, Class<T> clazz) {
		final Query query = database.query();
		query.constrain(clazz);
		return query.execute();
	}

	/**
	 * Opens the database read-only, like {@link #peekFormatVersion(WebOfTrust, File)}.
	 * @return The number of {@link Trust}s stored in it, for
	 *     {@link #checkHeapForUpgrade(long, long, int)}. */
	private static long peekTrustCount(File file) {
		final ExtObjectContainer container = openContainer(file, true);
		try {
			return getAll(new Db4oDatabase(container), Trust.class).size();
		} finally {
			// Not Db4oDatabase.close(): The rollback is not possible for a read-only database.
			container.close();
		}
	}

	/** Opens the database read-only.
	 *  @return The format version of the database. -1 if the file does not exist, or if it does not
	 *      contain exactly one {@link Configuration}. */
	private static int peekFormatVersion(WebOfTrust wot, File file) {
		if(!file.exists())
			return -1;
		
		final ExtObjectContainer container = openContainer(file, true);
		try {
			return getFormatVersion(wot, new Db4oDatabase(container));
		} finally {
			container.close(); // See peekTrustCount()
		}
	}

	/** @return -1 if the database does not contain exactly one {@link Configuration}. */
	@SuppressWarnings("deprecation")
	private static int getFormatVersion(WebOfTrust wot, Db4oDatabase database) {
		final ObjectSet<Configuration> result = getAll(database, Configuration.class);
		if(result.size() != 1)
			return -1;

		final Configuration config = result.next();
		config.initializeTransient(wot, database);
		// For the HashMaps to stay alive we need to activate to full depth.
		config.checkedActivate(4);
		return config.getDatabaseFormatVersion();
	}

	/** @return True if {@link Db4oDatabaseUpgrade} must upgrade the given opened database. */
	static boolean isUpgradeNeeded(WebOfTrust wot, Db4oDatabase database) {
		final int formatVersion = getFormatVersion(wot, database);
		return formatVersion != -1 && formatVersion < WebOfTrust.DATABASE_FORMAT_VERSION;
	}

	/**
	 * @return
	 *     True if {@link Configuration#getLastDefragDate()} indicated that the caller may do
	 *     database defragmentation now.
	 *     Will also call {@link Configuration#updateLastDefragDate()} and store the modified
	 *     configuration.
	 */
	@SuppressWarnings("deprecation")
	private static boolean tryUpdateLastDefragDate(WebOfTrust wot, Db4oDatabase database) {
		final ObjectSet<Configuration> result = getAll(database, Configuration.class);
		
		switch(result.size()) {
			case 1: {
				final Configuration config = result.next();
				config.initializeTransient(wot, database);
				// For the HashMaps to stay alive we need to activate to full depth.
				config.checkedActivate(4);
				
				Date lastDefragDate = config.getLastDefragDate();
				Date nextDefragDate
					= new Date(lastDefragDate.getTime() + Configuration.DEFAULT_DEFRAG_INTERVAL);
			
				if(!nextDefragDate.after(CurrentTimeUTC.get())) {
					config.updateLastDefragDate();
					config.storeAndCommit();
					return true;
				} else
					return false;
			}
			default:
				Logger.error(Db4oDatabaseFile.class, "tryUpdateLastDefragDate(): No Configuration found!");
				return false;
		}
	}

}
