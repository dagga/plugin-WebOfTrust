/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import plugins.WebOfTrust.database.Database;

/**
 * Starts {@link KillTestVictim} and kills it at a random time, like "kill -9", again and again. Each
 * time it checks that all committed transactions are there completely, and nothing of others.
 *
 * Arguments: directory, seconds, number of parallel processes, size (see {@link CrashModel}), and "write" or "copy".
 */
final class KillTest {

	/** Then another database is used. */
	private static final int MAX_KILLS_PER_DATABASE = 25;

	/** Contains the transaction 0. Null for "copy". */
	private static File sTemplate = null;

	private static final Map<String, Integer> sKills = new TreeMap<String, Integer>();

	private static final List<String> sAnomalies = Collections.synchronizedList(new ArrayList<String>());

	private final File mDirectory;

	private final long mEndTime;

	private final String mSize;

	private final Random mRandom;

	/** The output of the processes which used the current files. */
	private final List<String> mHistory = new ArrayList<String>();

	private int mTransactions = 0;

	/** See {@link CrashFiles#getUndoneCommits()}. */
	private int mUndoneCommits = 0;

	/** Snapshots which were read while transactions were written. */
	private int mSnapshots = 0;

	/** For how many of them the same process compared the content. The others were killed before, so the next one did that. */
	private int mCheckedUndoneCommits = 0;

	private boolean mUsesTemplate = false;

	private KillTest(File directory, long endTime, String size, long seed) {
		mDirectory = directory;
		mEndTime = endTime;
		mSize = size;
		mRandom = new Random(seed);
	}

	public static void main(String[] arguments) throws Exception {
		final long endTime = System.currentTimeMillis() + Integer.parseInt(arguments[1]) * 1000L;
		final boolean isCopy = arguments[4].equals("copy");
		if(!isCopy) {
			sTemplate = new File(arguments[0], "template.mv.db");
			CrashFiles.createH2(sTemplate, arguments[3]);
		}
		final List<Thread> threads = new ArrayList<Thread>();
		final List<KillTest> tests = new ArrayList<KillTest>();
		for(int i = 0; i < Integer.parseInt(arguments[2]); ++i) {
			final KillTest test = new KillTest(new File(arguments[0], "kill-" + arguments[4] + i), endTime, arguments[3],
				System.nanoTime() + i);
			final Thread thread = new Thread(() -> {
				try {
					if(isCopy)
						test.killCopying();
					else
						test.killWriting();
				} catch(Exception | Error e) {
					e.printStackTrace();
					sAnomalies.add("The test failed: " + e);
				}
			});
			tests.add(test);
			threads.add(thread);
			thread.start();
		}
		int transactions = 0;
		int undoneCommits = 0;
		int snapshots = 0;
		int checkedUndoneCommits = 0;
		for(int i = 0; i < threads.size(); ++i) {
			threads.get(i).join();
			transactions += tests.get(i).mTransactions;
			undoneCommits += tests.get(i).mUndoneCommits;
			snapshots += tests.get(i).mSnapshots;
			checkedUndoneCommits += tests.get(i).mCheckedUndoneCommits;
		}
		// The last check of each database is done by this process
		undoneCommits += CrashFiles.getUndoneCommits();
		checkedUndoneCommits += CrashFiles.getUndoneCommits();
		System.out.println("Kill test (" + arguments[4] + "), size " + arguments[3] + ": kills " + sKills
			+ (isCopy ? "" : ", committed transactions " + transactions + ", snapshots " + snapshots + ", interrupted commits which were undone " + undoneCommits
				+ " (content compared before the next kill: " + checkedUndoneCommits + ")") + ", ANOMALIES " + sAnomalies.size());
		for(String anomaly : sAnomalies)
			System.out.println("  " + anomaly);
		System.exit(sAnomalies.isEmpty() ? 0 : 1);
	}

	private static void countKill(String moment) {
		synchronized(sKills) {
			sKills.merge(moment, 1, Integer::sum);
		}
	}

	/** Keeps the files of an anomaly: The database, as it was before the last process was started ("before-last.mv.db"), and what all
	 *  processes did ("history.txt"). */
	private void reportAnomaly(String text) throws IOException {
		Files.write(new File(mDirectory, "history.txt").toPath(), mHistory);
		final File kept = new File(mDirectory.getPath() + "-anomaly" + System.currentTimeMillis());
		if(!mDirectory.renameTo(kept))
			throw new IOException("Cannot rename " + mDirectory);
		sAnomalies.add(text + "; see " + kept);
		clear();
	}

	private void clear() throws IOException {
		CrashFiles.clear(mDirectory);
		mHistory.clear();
	}


	/** A process which was killed, or finished before that. */
	private final class Victim {

		final List<String> mOutput = new ArrayList<String>();

		boolean mWasKilled;

		/**
		 * @param waitFor The time only begins when it prints this. Null for the start of the process.
		 * @param milliseconds It is killed after this time. -1 if it shall finish.
		 */
		Victim(String task, String waitFor, long milliseconds) throws Exception {
			final File file = new File(mDirectory, CrashFiles.NAME);
			if(file.exists())
				CrashFiles.copy(file, new File(mDirectory, "before-last.mv.db"));
			final ProcessBuilder builder = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-Xmx"
				+ System.getProperty("victim.heap", "256m"), "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC",
				"-cp", System.getProperty("java.class.path"), KillTestVictim.class.getName(), task, mDirectory.getPath(), mSize);
			builder.redirectErrorStream(true);
			final Process process = builder.start();
			final Object started = new Object();
			final boolean[] hasStarted = { waitFor == null };
			final Thread reader = new Thread(() -> {
				try(BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
					String line;
					while((line = in.readLine()) != null) {
						synchronized(started) {
							mOutput.add(line);
							if(waitFor != null && line.startsWith(waitFor)) {
								hasStarted[0] = true;
								started.notifyAll();
							}
						}
					}
				} catch(IOException e) {
					// The process was killed.
				}
				synchronized(started) {
					hasStarted[0] = true;
					started.notifyAll();
				}
			});
			reader.start();
			synchronized(started) {
				while(!hasStarted[0])
					started.wait();
			}
			if(milliseconds >= 0)
				mWasKilled = !process.waitFor(milliseconds, TimeUnit.MILLISECONDS);
			if(mWasKilled)
				process.destroyForcibly(); // SIGKILL, only for this process
			process.waitFor();
			reader.join();
			mHistory.add("--- " + task + ", " + (mWasKilled ? "killed " + milliseconds + " ms after "
				+ (waitFor != null ? waitFor : "the start") : "not killed"));
			mHistory.addAll(mOutput);
		}

		String getLast(String prefix) {
			for(int i = mOutput.size() - 1; i >= 0; --i) {
				if(mOutput.get(i).startsWith(prefix))
					return mOutput.get(i);
			}
			return null;
		}

		/** @return The number of the last line with the prefix. */
		int getLast(String prefix, int defaultValue) {
			final String line = getLast(prefix);
			return line != null ? Integer.parseInt(line.substring(prefix.length())) : defaultValue;
		}
	}


	/**
	 * Every second time there is no database, so the creation is interrupted, too. The other ones begin with a filled one: The
	 * transaction 0 is much larger than the others, and most processes would be killed before they finished it.
	 */
	private void useNewDatabase() throws IOException {
		clear();
		if(mUsesTemplate = !mUsesTemplate)
			CrashFiles.copy(sTemplate, new File(mDirectory, CrashFiles.NAME));
	}

	private void killWriting() throws Exception {
		useNewDatabase();
		int kills = 0;
		int lastCommitted = mUsesTemplate ? 0 : -1; // Must be there after the next start
		int lastBegun = lastCommitted; // May be there
		while(System.currentTimeMillis() < mEndTime) {
			final String task;
			final Victim victim;
			if(kills == 0 || mRandom.nextInt(4) == 0) {
				// While Java starts, the database is created, opened or checked
				task = "starting";
				victim = new Victim("write", null, 150 + mRandom.nextInt(900));
			} else if(mRandom.nextInt(3) == 0) {
				task = "opening and closing";
				victim = new Victim("open-close", "READ", mRandom.nextInt(1500));
			} else {
				task = "writing";
				victim = new Victim("write", "READ", mRandom.nextInt(1500));
			}
			final String anomaly = victim.getLast("ANOMALY");
			final int firstRead = getFirstRead(victim);
			if(victim.getLast("UNDONE") != null) {
				++mUndoneCommits;
				if(firstRead != Integer.MIN_VALUE && victim.getLast("ANOMALY") == null)
					++mCheckedUndoneCommits;
			}
			if(anomaly != null || !victim.mWasKilled) {
				reportAnomaly(task + ": " + (anomaly != null ? anomaly : "It ended: " + victim.mOutput));
				useNewDatabase();
				kills = 0;
				lastCommitted = lastBegun = mUsesTemplate ? 0 : -1;
				continue;
			}
			countKill(task);
			++kills;
			if(firstRead != Integer.MIN_VALUE && (firstRead < lastCommitted || firstRead > lastBegun)) {
				reportAnomaly(task + ": Read transaction " + firstRead + " after " + lastCommitted + " was committed, and "
					+ lastBegun + " was begun");
				useNewDatabase();
				kills = 0;
				lastCommitted = lastBegun = mUsesTemplate ? 0 : -1;
				continue;
			}
			if(firstRead != Integer.MIN_VALUE)
				lastCommitted = lastBegun = firstRead;
			final int committed = victim.getLast("COMMITTED ", lastCommitted);
			mSnapshots += victim.getLast("SNAPSHOTS ", 0);
			mTransactions += committed - lastCommitted;
			lastCommitted = committed;
			lastBegun = Math.max(lastBegun, victim.getLast("BEGIN ", lastBegun));

			if(kills >= MAX_KILLS_PER_DATABASE) {
				checkLast(lastCommitted, lastBegun);
				useNewDatabase();
				kills = 0;
				lastCommitted = lastBegun = mUsesTemplate ? 0 : -1;
			}
		}
		if(kills > 0)
			checkLast(lastCommitted, lastBegun);
	}

	private static int getFirstRead(Victim victim) {
		for(String line : victim.mOutput) {
			if(line.startsWith("READ "))
				return Integer.parseInt(line.substring(5));
		}
		return Integer.MIN_VALUE;
	}

	private void checkLast(int lastCommitted, int lastBegun) throws Exception {
		try {
			final int read = CrashFiles.check(new File(mDirectory, CrashFiles.NAME), mSize, true);
			if(read < lastCommitted || read > lastBegun)
				throw new IllegalStateException("Read transaction " + read + " after " + lastCommitted);
		} catch(RuntimeException e) {
			reportAnomaly("Last check: " + e);
		}
	}


	private void killCopying() throws Exception {
		final File file = new File(mDirectory, CrashFiles.NAME);
		final File db4oFile = new File(mDirectory, WebOfTrust.DATABASE_FILENAME);
		final File replacedFile = new File(file.getPath() + DatabaseMigration.REPLACED_FILE_EXTENSION);
		clear();
		final File source = new File(mDirectory.getPath() + "-source.db4o");
		source.delete();
		CrashFiles.createDb4o(source, mSize);
		CrashFiles.copy(source, db4oFile);
		long time = System.currentTimeMillis();
		final Victim first = new Victim("copy", "COPY", -1);
		time = System.currentTimeMillis() - time; // Longer than copying, so some are not killed

		boolean hasPrevious = false;
		while(System.currentTimeMillis() < mEndTime) {
			// Half of the time there is a previous copy, which must not get lost: It contains the transaction 1.
			hasPrevious = !hasPrevious;
			clear();
			if(hasPrevious) {
				final Database previous = CrashFiles.openH2(file);
				final CrashModel model = new CrashModel(mSize, true);
				for(int i = 0; i < 2; ++i) {
					model.store(previous);
					previous.commit();
					model.addNextTransaction();
				}
				previous.close();
				file.setLastModified(System.currentTimeMillis() - 60 * 1000);
			}
			CrashFiles.copy(source, db4oFile);
			db4oFile.setLastModified(System.currentTimeMillis());

			boolean isFinished = false;
			for(int kills = 0; !isFinished; ++kills) {
				// The last steps only take a moment, so many are killed near the end.
				final Victim victim = new Victim("copy", "COPY", kills > 10 ? -1
					: mRandom.nextBoolean() ? mRandom.nextInt((int)time) : (long)(time * (0.6 + 0.4 * mRandom.nextDouble())));
				if(victim.getLast("ANOMALY") != null) {
					reportAnomaly(victim.getLast("ANOMALY"));
					break;
				}
				if(victim.mWasKilled)
					countKill("copying");
				isFinished = victim.getLast("DONE") != null;
				final String error = checkCopy(file, db4oFile, replacedFile, hasPrevious, isFinished);
				if(error != null) {
					reportAnomaly(error);
					break;
				}
			}
		}
		source.delete();
		if(first.getLast("DONE") == null)
			reportAnomaly("The first copy failed: " + first.mOutput);
	}

	/** @return Null if everything is correct. */
	private String checkCopy(File file, File db4oFile, File replacedFile, boolean hasPrevious, boolean isFinished) {
		try {
			// Checking changes the files, so copies of them are used.
			final File checked = new File(mDirectory.getPath() + "-checked.mv.db");
			final boolean isCopyNeeded = DatabaseMigration.isCopyNeeded(db4oFile, file);
			if(isFinished && isCopyNeeded)
				return "The copy is finished, but would not be used";
			if(!isCopyNeeded) {
				CrashFiles.copy(file, checked);
				final int transaction = CrashFiles.check(checked, mSize, false);
				if(transaction != 0)
					return "The copy contains transaction " + transaction;
			}
			if(hasPrevious) {
				CrashFiles.copy(replacedFile.exists() ? replacedFile : file, checked);
				final int transaction = CrashFiles.check(checked, mSize, true);
				if(transaction != 1)
					return "The previous database is lost, there is one with transaction " + transaction;
			}
			final File checkedDb4o = new File(mDirectory.getPath() + "-checked.db4o");
			CrashFiles.copy(db4oFile, checkedDb4o);
			CrashFiles.check(checkedDb4o, mSize, false);
			checked.delete();
			checkedDb4o.delete();
			return null;
		} catch(Exception | Error e) {
			e.printStackTrace();
			return "After copying was killed: " + e;
		}
	}

}
