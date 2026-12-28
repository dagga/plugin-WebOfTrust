/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import java.io.File;

import plugins.WebOfTrust.CrashFiles.Control;
import plugins.WebOfTrust.database.Database;

/** Is started by {@link PowerFailureTest}, while filelog.c records what it writes. Puts "BEGIN n", "COMMIT" and "COMMITTED n"
 *  into the log: Before the transaction n, before its commit, and after it. Also "COPIED" after {@link DatabaseMigration} has finished. */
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
			final Database database = CrashFiles.openH2(file);
			final CrashModel model = new CrashModel(size, true);
			model.read(database);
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
				control.write("COMMITTED " + model.getTransaction());
			}
			database.close();
		}
	}

	private PowerFailureRecorder() { }

}
