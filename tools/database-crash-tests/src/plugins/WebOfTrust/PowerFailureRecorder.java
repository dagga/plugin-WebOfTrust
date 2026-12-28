/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import java.io.File;
import java.io.IOException;

import plugins.WebOfTrust.CrashFiles.Control;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.DatabaseListener;

/**
 * Is started by {@link PowerFailureTest}, while filelog.c records what it writes. Puts what it does into the log:
 * <ul>
 * <li>"OPEN" and "CLOSE": Before the database is opened or closed. "CLOSED": Afterwards.</li>
 * <li>"READ n": It is open and contains the transaction n.</li>
 * <li>"BEGIN n", "COMMIT", "COMMITTED n": Before the transaction n, before its commit, after commit() returned.</li>
 * <li>"COMPACT n": The transaction is committed, but commit() still makes the file smaller.</li>
 * <li>"COPIED": {@link DatabaseMigration} has finished.</li>
 * </ul>
 */
final class PowerFailureRecorder {

	private static final int TIMES_OPENED = 3;

	public static void main(String[] arguments) throws Exception {
		final File directory = new File(arguments[0]);
		final String size = arguments[1];
		final int transactions = Integer.parseInt(arguments[2]);
		final Control control = new Control(directory);
		final File file = new File(directory, CrashFiles.NAME);
		if(transactions == 0) {
			final File db4oFile = new File(directory, WebOfTrust.DATABASE_FILENAME);
			final DatabaseMigration.Result result
				= DatabaseMigration.copy(CrashFiles.openDb4o(db4oFile), db4oFile, file);
			if(!result.isSuccessful())
				throw new IllegalStateException(result.getError());
			control.write("COPIED");
			return;
		}

		for(int i = 0; i < TIMES_OPENED; ++i) {
			control.write("OPEN");
			final Database database = CrashFiles.openH2(file);
			final CrashModel model = new CrashModel(size, true);
			final int read = model.read(database);
			control.write("READ " + read);
			final SnapshotReader reader = new SnapshotReader(database, size, read);
			database.addListener(new DatabaseListener() {
				@Override public void afterCommit() {
					try {
						control.write("COMPACT " + (model.getTransaction() + 1));
					} catch(IOException e) {
						throw new IllegalStateException(e);
					}
				}
			});
			for(int j = 0; j < transactions / TIMES_OPENED; ++j) {
				CrashFiles.checkSize(file);
				if(j % 5 == 4) {
					model.storeUnwanted(database);
					database.rollback();
				}
				control.write("BEGIN " + (model.getTransaction() + 1));
				model.store(database);
				control.write("COMMIT");
				database.commit();
				model.addNextTransaction();
				reader.setLastCommitted(model.getTransaction());
				control.write("COMMITTED " + model.getTransaction());
			}
			reader.beforeClose();
			control.write("CLOSE");
			database.close();
			control.write("CLOSED");
		}
	}

	private PowerFailureRecorder() { }

}
