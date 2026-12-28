/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.h2.H2Database;

import com.db4o.Db4o;
import com.db4o.reflect.jdk.JdkReflector;

/** What the crash tests have in common. */
final class CrashFiles {

	static final String NAME = "WebOfTrust.mv.db";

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
