/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import plugins.WebOfTrust.CrashFiles.Control;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.h2.DatabaseException;

/**
 * Simulates that the disk becomes full, by filelog.c: So nothing is really filled. After a transaction failed this does the same as
 * WebOfTrust, {@link Database#rollback()}, and checks that all committed transactions are still there completely, and nothing of others.
 * Then the disk has free space again, and the database must work without being opened again.
 *
 * Must be started with filelog.c, see run.sh. Arguments: directory (the one which filelog.c observes), seconds, size (see
 * {@link CrashModel}).
 */
final class DiskFullTest {

	private static final int TRANSACTIONS_PER_DATABASE = 60;

	private static final Map<String, Integer> sEvents = new TreeMap<String, Integer>();

	private static void count(String event) {
		sEvents.merge(event, 1, Integer::sum);
	}

	public static void main(String[] arguments) throws Exception {
		final File directory = new File(arguments[0]);
		final long endTime = System.currentTimeMillis() + Integer.parseInt(arguments[1]) * 1000L;
		final long seed = System.nanoTime();
		final Random random = new Random(seed);
		final List<String> anomalies = new ArrayList<String>();
		CrashFiles.clear(directory);
		while(System.currentTimeMillis() < endTime && anomalies.size() < 5) {
			CrashFiles.clear(directory);
			try {
				testDatabase(directory, arguments[2], random, endTime);
			} catch(Exception | Error e) {
				e.printStackTrace();
				anomalies.add(e.toString());
				final File kept = new File(directory.getPath() + "-anomaly" + System.currentTimeMillis());
				if(directory.renameTo(kept))
					CrashFiles.clear(directory);
			}
		}
		if(!sEvents.containsKey("failed transactions"))
			anomalies.add("Nothing failed, was this started without filelog.c?");
		System.out.println("Disk full test, size " + arguments[2] + ": " + sEvents + ", ANOMALIES " + anomalies.size());
		for(String anomaly : anomalies)
			System.out.println("  " + anomaly);
		System.exit(anomalies.isEmpty() ? 0 : 1);
	}

	private static void testDatabase(File directory, String size, Random random, long endTime) throws Exception {
		final Control control = new Control(directory);
		control.write("FREE");
		final File file = new File(directory, CrashFiles.NAME);
		Database database = CrashFiles.openH2(file);
		CrashModel model = new CrashModel(size, true);
		commitNext(database, model);
		try {
			while(model.getTransaction() < TRANSACTIONS_PER_DATABASE && System.currentTimeMillis() < endTime) {
				CrashFiles.checkSize(file);
				// Often within the first transaction, and at each stage of it
				final long free = (long)Math.pow(2, random.nextDouble() * 24) - 1;
				control.write((random.nextInt(3) == 0 ? "FULLSYNC " : "FULL ") + free);
				count("full disks");

				int lastCommitted = model.getTransaction();
				boolean isFailed = false;
				for(int i = 0; i < 12; ++i) {
					try {
						commitNext(database, model);
						lastCommitted = model.getTransaction();
						if(isFailed)
							count("commits after a failed one");
					} catch(DatabaseException e) {
						isFailed = true;
						count("failed transactions");
						try {
							database.rollback();
						} catch(DatabaseException e2) {
							count("failed rollbacks while the disk was full");
						}
						if(random.nextBoolean())
							break;
						// Try again like WebOfTrust would. The failed commit can be complete, so the next number can be another one.
						try {
							final CrashModel current = new CrashModel(size, true);
							check(current.read(database), lastCommitted);
							model = current;
							lastCommitted = model.getTransaction();
						} catch(DatabaseException e2) {
							count("failed reads while the disk was full");
							break;
						}
					}
				}

				final boolean isClosed = random.nextInt(4) == 0;
				if(isClosed) {
					try {
						database.close();
					} catch(DatabaseException e) {
						count("exceptions of close() while the disk was full");
					}
				}
				control.write("FREE");
				if(isClosed) {
					count("closed while the disk was full");
					database = CrashFiles.openH2(file);
				} else
					database.rollback();
				model = new CrashModel(size, true);
				check(model.read(database), lastCommitted);

				// The content must also be the same in the file.
				commitNext(database, model);
				if(random.nextInt(4) == 0) {
					database.close();
					database = CrashFiles.openH2(file);
					final int transaction = new CrashModel(size, true).read(database);
					if(transaction != model.getTransaction())
						throw new IllegalStateException("Opened again: Read transaction " + transaction + " instead of " + model.getTransaction());
				}
			}
		} finally {
			control.write("FREE");
			database.close();
		}
	}

	private static void commitNext(Database database, CrashModel model) {
		model.store(database);
		database.commit();
		model.addNextTransaction();
	}

	/** The transaction which failed may be complete, but then all of it. */
	private static void check(int read, int lastCommitted) {
		if(read < lastCommitted || read > lastCommitted + 1)
			throw new IllegalStateException("Read transaction " + read + " after " + lastCommitted + " was committed");
		if(read > lastCommitted)
			count("failed commits which were complete");
	}

	private DiskFullTest() { }

}
