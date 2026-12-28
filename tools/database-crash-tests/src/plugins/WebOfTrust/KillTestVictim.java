/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import java.io.File;

import plugins.WebOfTrust.database.Database;

/**
 * Is killed by {@link KillTest}. Always checks the whole content of the database before it changes
 * something. The output tells how far it got:
 * <ul>
 * <li>"READ n": The database was opened, and contains exactly the transactions up to n.</li>
 * <li>"BEGIN n" and "COMMITTED n": Before and after the transaction n.</li>
 * <li>"SNAPSHOTS n": The number of snapshots which {@link SnapshotReader} has read meanwhile.</li>
 * <li>"DONE": The task is finished.</li>
 * <li>"ANOMALY ...": Something is wrong.</li>
 * </ul>
 */
final class KillTestVictim {

	/** Null if this process did not commit anything yet. */
	private static Integer sLastCommitted = null;

	public static void main(String[] arguments) {
		final File directory = new File(arguments[1]);
		final File file = new File(directory, CrashFiles.NAME);
		final String size = arguments[2];
		try {
			switch(arguments[0]) {
				case "write":
					write(file, size, Integer.MAX_VALUE);
					break;
				case "open-close":
					while(true)
						write(file, size, 1);
				case "copy":
					copy(directory, file, size);
					break;
				default:
					throw new IllegalArgumentException(arguments[0]);
			}
			print("DONE");
		} catch(Throwable e) {
			e.printStackTrace();
			print("ANOMALY " + e);
			System.exit(1);
		}
	}

	private static void print(String line) {
		System.out.println(line);
		System.out.flush();
	}

	private static void write(File file, String size, int transactionCount) {
		final int undoneCommits = CrashFiles.getUndoneCommits();
		final Database database = CrashFiles.openH2(file);
		if(CrashFiles.getUndoneCommits() > undoneCommits)
			print("UNDONE");
		final CrashModel model = new CrashModel(size, true);
		final int read = model.read(database);
		if(sLastCommitted != null && read != sLastCommitted)
			throw new IllegalStateException("Read transaction " + read + " after " + sLastCommitted + " was committed and closed");
		print("READ " + read);
		final SnapshotReader reader = new SnapshotReader(database, size, read);
		for(int i = 0; i < transactionCount; ++i) {
			CrashFiles.checkSize(file);
			if(i % 5 == 4) {
				model.storeUnwanted(database);
				database.rollback();
			}
			final int transaction = model.getTransaction() + 1;
			print("BEGIN " + transaction);
			model.store(database);
			database.commit();
			model.addNextTransaction();
			sLastCommitted = transaction;
			reader.setLastCommitted(transaction);
			print("COMMITTED " + transaction);
			reader.check();
			print("SNAPSHOTS " + reader.getSnapshotCount());
		}
		reader.beforeClose();
		database.close();
	}

	/** Does what WebOfTrust does at startup, and checks what it gets. */
	private static void copy(File directory, File file, String size) throws Exception {
		final File db4oFile = new File(directory, WebOfTrust.DATABASE_FILENAME);
		if(DatabaseMigration.isCopyNeeded(db4oFile, file)) {
			print("COPY");
			final DatabaseMigration.Result result = DatabaseMigration.copy(CrashFiles.openDb4o(db4oFile), db4oFile, file);
			if(!result.isSuccessful())
				throw new IllegalStateException("Copying failed", result.getError());
		}
		print("COPIED");
		if(DatabaseMigration.isCopyNeeded(db4oFile, file))
			throw new IllegalStateException("It would be copied again");
	}

	private KillTestVictim() { }

}
