/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.atomic.AtomicInteger;

import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.h2.H2BulkCopy;
import plugins.WebOfTrust.database.h2.H2Database;

import com.db4o.Db4o;
import com.db4o.reflect.jdk.JdkReflector;

import freenet.support.Logger;
import freenet.support.Logger.LogLevel;
import freenet.support.LoggerHook;

/** What the crash tests have in common. */
final class CrashFiles {

	static final String NAME = "WebOfTrust.mv.db";

	private static final AtomicInteger sUndoneCommits = new AtomicInteger();

	static {
		Logger.globalAddHook(new LoggerHook(LogLevel.WARNING) {
			@Override public void log(Object object, Class<?> source, String message, Throwable error, LogLevel priority) {
				// The class is not visible here
				if(source != null && source.getName().equals("plugins.WebOfTrust.database.h2.InterruptedCommit"))
					sUndoneCommits.incrementAndGet();
			}
		});
	}

	/** @return How often a commit was interrupted so late that H2 needed help to undo it when this process opened the file. If this is 0, the
	 *  transactions were too small to test that. */
	static int getUndoneCommits() {
		return sUndoneCommits.get();
	}

	static Database openH2(File file) {
		return H2Database.open(file, PersistentClasses.CLASSES);
	}

	/** With the same configuration as WebOfTrust, as far as it matters here. */
	static Database openDb4o(File file) {
		final com.db4o.config.Configuration config = Db4o.newConfiguration();
		config.reflectWith(new JdkReflector(CrashFiles.class.getClassLoader()));
		config.activationDepth(Persistent.DEFAULT_ACTIVATION_DEPTH);
		config.updateDepth(1);
		config.exceptionsOnNotStorable(true);
		config.automaticShutDown(false);
		config.callbacks(false);
		config.classActivationDepthConfigurable(false);
		return new Db4oDatabase(Db4o.openFile(config, file.getAbsolutePath()).ext());
	}

	/** Creates a db4o database which contains the transaction 0. */
	static void createDb4o(File file, String size) {
		final Database database = openDb4o(file);
		new CrashModel(size, false).store(database);
		database.commit();
		database.close();
	}

	/** Creates a database of the current version which contains the transaction 0. It is copied from db4o because that is much faster
	 *  for a large one, and the file is ten times smaller, see {@link H2BulkCopy}. */
	static void createH2(File file, String size) throws IOException {
		final File db4oFile = new File(file.getPath() + ".db4o");
		Files.deleteIfExists(db4oFile.toPath());
		Files.deleteIfExists(file.toPath());
		createDb4o(db4oFile, size);
		final Database db4o = openDb4o(db4oFile);
		H2BulkCopy.copy(db4o, db4oFile, file, PersistentClasses.CLASSES);
		db4o.close();
		Files.delete(db4oFile.toPath());
		System.out.println("Size of the database: " + file.length());
	}

	/** Compares the content with the {@link CrashModel}, and closes the file.
	 *  @return The number of the last transaction. */
	static int check(File file, String size, boolean isSorted) {
		final Database database = file.getName().endsWith(".db4o") ? openDb4o(file) : openH2(file);
		try {
			return new CrashModel(size, isSorted).read(database);
		} finally {
			database.close();
		}
	}

	static void copy(File source, File target) throws IOException {
		Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
	}

	/** Creates the directory if it does not exist. */
	static void clear(File directory) throws IOException {
		Files.createDirectories(directory.toPath());
		for(File file : directory.listFiles())
			Files.delete(file.toPath());
	}

	/** The database may only become so large if something is wrong. */
	static void checkSize(File file) {
		if(file.length() > 2L * 1024 * 1024 * 1024)
			throw new IllegalStateException("Stopped because the file is too large: " + file.length());
	}

	/** Passes something to filelog.c */
	static final class Control {

		private final FileOutputStream mFile;

		/** @param directory The value of FILELOG_DIR. */
		Control(File directory) throws IOException {
			mFile = new FileOutputStream(new File(directory, "control"));
		}

		void write(String text) throws IOException {
			mFile.write(text.getBytes("US-ASCII"));
		}
	}

	private CrashFiles() { }

}
