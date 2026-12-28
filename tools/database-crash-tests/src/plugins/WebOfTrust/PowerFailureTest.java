/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * Simulates power failures: {@link PowerFailureRecorder} uses the database once, while filelog.c records everything which it
 * writes. Then this creates the files which can be on the disk if the power fails at a random moment, and checks each of them.
 *
 * What was written before fsync() is on the disk. Of what was written after it, a random part is, in blocks of 4 KiB. Creating,
 * renaming and deleting files are not reordered, and fsync() of any file makes the earlier ones of them durable, as the
 * journals of ext4, btrfs, XFS and NTFS do it.
 *
 * It can also simulate that the process is killed: Then everything which was written before is in the files, and maybe the beginning
 * of the next write. {@link KillTest} does that with real processes, but it rarely hits the short moments which matter.
 *
 * The files of one of the failures are the beginning of the next recording. So failures are also simulated while the database is
 * opened after a previous one, and several happen without closing it.
 *
 * Arguments: directory, seconds, size (see {@link CrashModel}), the number of transactions of a recording or 0 for
 * {@link DatabaseMigration}, "power" or "kill", and optionally the seed of a previous run.
 */
final class PowerFailureTest {

	private static final int BLOCK_SIZE = 4096;

	private static final int HEADER_SIZE = 21;

	/** The failures are simulated in batches of this size, sorted by their time: The files are only created once per batch, and then
	 *  changed. There is one batch per recording. */
	private static final int BATCH_SIZE = 30;

	/** Then the next recording begins with a new database. */
	private static final int MAX_FAILURES_IN_A_ROW = 6;

	/** A larger database is not created by the recorded process, as this takes too long. */
	private static final int MAX_CREATED_TRUSTS = 20000;

	/** The mark of {@link PowerFailureRecorder} after which all failures happen. Null for all. */
	private static final String ONLY_MOMENT = System.getProperty("moment");

	/** A change which filelog.c recorded. */
	private static final class Operation {
		char mType;
		/** A number which is never used again, unlike the one of filelog.c */
		int mFile;
		/** The position in the file, for 'W' and 'T'. */
		long mPosition;
		int mLength;
		/** The position of the data in the log. */
		long mDataPosition;
		/** The data of all types except 'W'. */
		String mText;
	}

	private final File mDirectory;

	private final String mSize;

	private final boolean mIsCopy;

	/** False if power failures are simulated. */
	private final boolean mIsKill;

	private final Random mRandom;

	private final List<Operation> mOperations = new ArrayList<Operation>();

	private FileChannel mLog;

	private int mFileCount = 0;

	/** The files when the recording begins: Of the previous failure, or of a new database. Maybe none, then the creation is recorded, too. */
	private final File mStart;

	/** The numbers of {@link #mStart} in {@link Operation#mFile}. */
	private final Map<String, Integer> mStartNames = new HashMap<String, Integer>();

	/** The transactions which {@link #mStart} must contain at least, and can contain at most. */
	private int mStartCommitted = -1;

	private int mStartBegun = -1;

	private int mFailuresInARow = 0;

	/** Contains the transaction 0 */
	private final File mTemplate;

	private boolean mUsesTemplate = false;

	/** Key = what the process was doing. */
	private final Map<String, Integer> mMoments = new TreeMap<String, Integer>();

	private final List<String> mAnomalies = new ArrayList<String>();

	private int mFailures = 0;

	/** The failures at which the last commit, which had not returned yet, was complete nevertheless. */
	private int mUnconfirmedCommits = 0;

	private int mUnusedCopies = 0;


	public static void main(String[] arguments) throws Exception {
		final File directory = new File(arguments[0], "power-failure" + arguments[3]);
		final long endTime = System.currentTimeMillis() + Integer.parseInt(arguments[1]) * 1000L;
		final long seed = arguments.length > 5 ? Long.parseLong(arguments[5]) : new Random().nextInt(1000000);
		final int transactions = Integer.parseInt(arguments[3]);
		final PowerFailureTest test = new PowerFailureTest(directory, arguments[2], transactions, arguments[4].equals("kill"), seed);
		do {
			test.record(transactions);
			do {
				test.simulateBatch(endTime);
			} while(test.mIsCopy && System.currentTimeMillis() < endTime);
		} while(System.currentTimeMillis() < endTime);
		System.out.println((test.mIsKill ? "Simulated kills" : "Simulated power failures") + " (" + (test.mIsCopy ? "copy" : "write") + "), size "
			+ arguments[2] + ", seed " + seed + ": failures " + test.mFailures + " " + test.mMoments + ", "
			+ (test.mIsCopy ? "copy not finished " + test.mUnusedCopies : "complete before commit() returned " + test.mUnconfirmedCommits
				+ ", interrupted commits which were undone " + CrashFiles.getUndoneCommits()) + ", ANOMALIES " + test.mAnomalies.size());
		for(String anomaly : test.mAnomalies)
			System.out.println("  " + anomaly);
		System.exit(test.mAnomalies.isEmpty() ? 0 : 1);
	}

	private PowerFailureTest(File directory, String size, int transactions, boolean isKill, long seed) throws Exception {
		mDirectory = directory;
		mSize = size;
		mIsCopy = transactions == 0;
		mIsKill = isKill;
		mRandom = new Random(seed);
		mStart = new File(directory, "start");
		CrashFiles.clear(mStart);
		mTemplate = new File(directory, "template.mv.db");
		if(!mIsCopy)
			CrashFiles.createH2(mTemplate, size);
	}

	private void useNewDatabase() throws IOException {
		CrashFiles.clear(mStart);
		mStartCommitted = mStartBegun = -1;
		mFailuresInARow = 0;
		mUsesTemplate = !mUsesTemplate || Integer.parseInt(mSize.split(",")[1]) > MAX_CREATED_TRUSTS;
		if(mUsesTemplate && !mIsCopy) {
			CrashFiles.copy(mTemplate, new File(mStart, CrashFiles.NAME));
			mStartCommitted = mStartBegun = 0;
		}
	}

	/** Starts {@link PowerFailureRecorder} with the files of {@link #mStart}. */
	private void record(int transactions) throws Exception {
		if(mFailuresInARow == 0)
			useNewDatabase();
		final File recorded = new File(mDirectory, "recorded");
		CrashFiles.clear(recorded);
		mOperations.clear();
		mFileCount = 0;
		mStartNames.clear();
		for(File file : mStart.listFiles()) {
			CrashFiles.copy(file, new File(recorded, file.getName()));
			mStartNames.put(file.getName(), mFileCount++);
		}
		if(mIsCopy)
			CrashFiles.createDb4o(new File(recorded, WebOfTrust.DATABASE_FILENAME), mSize);
		final File log = new File(mDirectory, "log");
		if(mLog != null)
			mLog.close();
		log.delete();

		final ProcessBuilder builder = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-Xmx512m",
			"-cp", System.getProperty("java.class.path"), PowerFailureRecorder.class.getName(), recorded.getPath(), mSize,
			Integer.toString(transactions));
		builder.environment().put("LD_PRELOAD", System.getProperty("filelog"));
		builder.environment().put("FILELOG_DIR", recorded.getPath());
		builder.environment().put("FILELOG", log.getPath());
		if(builder.inheritIO().start().waitFor() != 0)
			throw new IllegalStateException("Recording failed");
		mLog = FileChannel.open(log.toPath());
		readLog(log);
	}

	private void readLog(File log) throws IOException {
		final Map<Long, Integer> files = new HashMap<Long, Integer>(); // Key = the number in the log
		final Map<String, Integer> names = new HashMap<String, Integer>(mStartNames);
		long position = 0;
		try(DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(log.toPath()), 1 << 20))) {
			final byte[] headerBytes = new byte[HEADER_SIZE];
			while(true) {
				try {
					in.readFully(headerBytes);
				} catch(EOFException e) {
					break;
				}
				final ByteBuffer header = ByteBuffer.wrap(headerBytes).order(ByteOrder.nativeOrder());
				final Operation operation = new Operation();
				operation.mType = (char)header.get();
				final long file = header.getLong();
				operation.mPosition = header.getLong();
				operation.mLength = header.getInt();
				operation.mDataPosition = position + HEADER_SIZE;
				position = operation.mDataPosition + operation.mLength;
				if(operation.mType == 'W') {
					for(int rest = operation.mLength; rest > 0; )
						rest -= in.skipBytes(rest);
				} else {
					final byte[] text = new byte[operation.mLength];
					in.readFully(text);
					operation.mText = new String(text, "UTF-8");
				}

				switch(operation.mType) {
					case 'O':
						final boolean isNew = !names.containsKey(operation.mText);
						if(isNew)
							names.put(operation.mText, mFileCount++);
						files.put(file, names.get(operation.mText));
						if(!isNew)
							continue;
						operation.mFile = files.get(file);
						break;
					case 'R':
					case 'U':
						applyToNames(operation, names);
						break;
					case 'W':
					case 'T':
					case 'F':
						operation.mFile = files.get(file);
						break;
					case 'D':
					case 'M':
						break;
					default:
						throw new IOException("The log is damaged: " + operation.mType);
				}
				mOperations.add(operation);
			}
		}
	}

	private static void applyToNames(Operation operation, Map<String, Integer> names) {
		switch(operation.mType) {
			case 'O':
				names.put(operation.mText, operation.mFile);
				break;
			case 'R':
				final int separator = operation.mText.indexOf(0);
				final Integer file = names.remove(operation.mText.substring(0, separator));
				if(file != null) // Others are not recorded
					names.put(operation.mText.substring(separator + 1), file);
				break;
			case 'U':
				names.remove(operation.mText);
				break;
			default:
				throw new IllegalArgumentException("Does not change a name: " + operation.mType);
		}
	}

	private static boolean isNameOperation(Operation operation) {
		return operation.mType == 'O' || operation.mType == 'R' || operation.mType == 'U';
	}

	/** @return For each kind of mark in the log: The numbers of operations after which a failure happens between this mark and the next one. */
	private List<List<Integer>> getTimesByMoment() throws IOException {
		final Map<String, List<Integer>> result = new TreeMap<String, List<Integer>>();
		String moment = "";
		for(int i = 0; i < mOperations.size(); ++i) {
			if(mOperations.get(i).mType == 'M')
				moment = mOperations.get(i).mText.split(" ")[0];
			result.computeIfAbsent(moment, key -> new ArrayList<Integer>()).add(i + 1);
		}
		if(ONLY_MOMENT != null) {
			result.keySet().retainAll(Collections.singleton(ONLY_MOMENT));
			if(result.isEmpty())
				throw new IOException("Nothing was written after " + ONLY_MOMENT);
		}
		return new ArrayList<List<Integer>>(result.values());
	}

	private void simulateBatch(long endTime) throws Exception {
		final int[] times = new int[BATCH_SIZE]; // The number of operations before the failure
		final List<List<Integer>> timesByMoment = getTimesByMoment();
		for(int i = 0; i < times.length; ++i) {
			if(ONLY_MOMENT != null || mRandom.nextBoolean()) { // Otherwise most would happen in the few moments in which H2 writes much
				final List<Integer> timesOfMoment = timesByMoment.get(mRandom.nextInt(timesByMoment.size()));
				times[i] = timesOfMoment.get(mRandom.nextInt(timesOfMoment.size()));
				continue;
			}
			times[i] = 1 + mRandom.nextInt(mOperations.size());
			if(mRandom.nextInt(3) == 0) { // While files are created, renamed or deleted
				while(times[i] < mOperations.size() && !isNameOperation(mOperations.get(times[i])))
					++times[i];
				times[i] = Math.max(1, Math.min(mOperations.size(), times[i] + mRandom.nextInt(9) - 4));
			}
		}
		Arrays.sort(times);

		// What is on the disk for certain. Each file contains the operations before mDurable[file].
		CrashFiles.clear(new File(mDirectory, "images"));
		final RandomAccessFile[] images = new RandomAccessFile[mFileCount];
		final int[] durable = new int[mFileCount];
		for(Map.Entry<String, Integer> file : mStartNames.entrySet())
			CrashFiles.copy(new File(mStart, file.getKey()), getImage(file.getValue()));
		for(int i = 0; i < mFileCount; ++i)
			images[i] = new RandomAccessFile(getImage(i), "rw");
		final File nextStart = new File(mDirectory, "next-start");
		CrashFiles.clear(nextStart);
		int nextCommitted = -1;
		int nextBegun = -1;
		boolean hasNextStart = false;
		final int[] lastSync = new int[mFileCount];
		int durableNames = 0;
		int next = 0;
		for(int time : times) {
			if(System.currentTimeMillis() >= endTime)
				break;
			for(; next < time; ++next) {
				final Operation operation = mOperations.get(next);
				if(operation.mType == 'F')
					lastSync[operation.mFile] = next;
				if(operation.mType == 'F' || operation.mType == 'D')
					durableNames = next;
			}
			if(mIsKill) {
				Arrays.fill(lastSync, time);
				durableNames = time;
			}
			int firstVolatile = time;
			for(int file = 0; file < mFileCount; ++file)
				firstVolatile = Math.min(firstVolatile, durable[file]);
			for(int i = firstVolatile; i < time; ++i) {
				final Operation operation = mOperations.get(i);
				if((operation.mType == 'W' || operation.mType == 'T') && i >= durable[operation.mFile] && i < lastSync[operation.mFile])
					apply(operation, images[operation.mFile], 1);
			}
			for(int file = 0; file < mFileCount; ++file)
				durable[file] = Math.max(durable[file], lastSync[file]);

			final int[] range = simulate(time, durable, durableNames);
			// Any of them, but the time may end before the last one
			if(range != null && (!hasNextStart || mRandom.nextInt(5) == 0)) {
				CrashFiles.clear(nextStart);
				for(File file : getOriginals().listFiles())
					CrashFiles.copy(file, new File(nextStart, file.getName()));
				nextCommitted = range[0];
				nextBegun = range[1];
				hasNextStart = true;
			}
		}
		for(RandomAccessFile image : images)
			image.close();

		if(!hasNextStart || ++mFailuresInARow >= MAX_FAILURES_IN_A_ROW || mIsCopy) {
			mFailuresInARow = 0;
			return;
		}
		CrashFiles.clear(mStart);
		for(File file : nextStart.listFiles())
			CrashFiles.copy(file, new File(mStart, file.getName()));
		mStartCommitted = nextCommitted;
		mStartBegun = nextBegun;
	}

	/** The files as they were after the simulated failure. Checking them changes them. */
	private File getOriginals() {
		return new File(mDirectory, "originals");
	}

	private File getImage(int file) {
		return new File(new File(mDirectory, "images"), Integer.toString(file));
	}

	/** @param probability The one of each block to be written. */
	private void apply(Operation operation, RandomAccessFile file, double probability) throws IOException {
		if(operation.mType == 'T') {
			if(probability == 1 || mRandom.nextDouble() < probability)
				file.setLength(operation.mPosition);
			return;
		}
		int offset = 0;
		while(offset < operation.mLength) {
			final int length = probability == 1 ? operation.mLength : (int)Math.min(operation.mLength - offset,
				BLOCK_SIZE - (operation.mPosition + offset) % BLOCK_SIZE);
			if(probability == 1 || mRandom.nextDouble() < probability) {
				long from = operation.mDataPosition + offset;
				long to = operation.mPosition + offset;
				for(long rest = length; rest > 0; ) {
					final long copied = mLog.transferTo(from, rest, file.getChannel().position(to));
					from += copied;
					to += copied;
					rest -= copied;
				}
			}
			offset += length;
		}
	}

	/** @return The first and last transaction which the files can contain. Null if they are not correct. */
	private int[] simulate(int time, int[] durable, int durableNames) throws Exception {
		++mFailures;
		final double probability = mRandom.nextInt(3) / 2.0;
		final Map<String, Integer> names = new HashMap<String, Integer>(mStartNames);
		boolean isNameLost = false;
		int lastCommitted = mStartCommitted;
		int lastBegun = mStartBegun;
		String moment = "";
		boolean isCopied = false;
		for(int i = 0; i < time; ++i) {
			final Operation operation = mOperations.get(i);
			if(isNameOperation(operation)) {
				isNameLost |= i >= durableNames && mRandom.nextDouble() >= probability; // Then also all later ones
				if(!isNameLost)
					applyToNames(operation, names);
			} else if(operation.mType == 'M') {
				final String[] words = operation.mText.split(" ");
				moment = words[0];
				if(moment.equals("COMMITTED") || moment.equals("COMPACT") || moment.equals("READ"))
					lastCommitted = lastBegun = Integer.parseInt(words[1]);
				else if(moment.equals("BEGIN"))
					lastBegun = Integer.parseInt(words[1]);
				else if(moment.equals("COPIED"))
					isCopied = true;
			}
		}
		mMoments.merge("after " + moment, 1, Integer::sum);

		final File result = new File(mDirectory, "result");
		CrashFiles.clear(result);
		for(Map.Entry<String, Integer> entry : names.entrySet()) {
			final File file = new File(result, entry.getKey());
			CrashFiles.copy(getImage(entry.getValue()), file);
			try(RandomAccessFile access = new RandomAccessFile(file, "rw")) {
				for(int i = durable[entry.getValue()]; i < time; ++i) {
					final Operation operation = mOperations.get(i);
					if((operation.mType == 'W' || operation.mType == 'T') && operation.mFile == entry.getValue() && probability > 0)
						apply(operation, access, probability);
				}
				final Operation interrupted = time < mOperations.size() ? mOperations.get(time) : null;
				if(mIsKill && interrupted != null && interrupted.mType == 'W' && interrupted.mFile == entry.getValue() && mRandom.nextBoolean()) {
					// Linux can stop a write after each page if the process is killed.
					final Operation begin = new Operation();
					begin.mType = 'W';
					begin.mPosition = interrupted.mPosition;
					begin.mDataPosition = interrupted.mDataPosition;
					begin.mLength = mRandom.nextInt((interrupted.mLength + BLOCK_SIZE - 1) / BLOCK_SIZE) * BLOCK_SIZE;
					apply(begin, access, 1);
				}
			}
		}

		CrashFiles.clear(getOriginals());
		for(File file : result.listFiles())
			CrashFiles.copy(file, new File(getOriginals(), file.getName()));
		final File file = new File(result, CrashFiles.NAME);
		try {
			if(mIsCopy)
				checkCopy(file, isCopied);
			else
				checkTransactions(file, lastCommitted, lastBegun);
			return new int[] { lastCommitted, lastBegun };
		} catch(Exception | Error e) {
			final String message = "Failure after " + moment + ", " + mFailuresInARow + " earlier ones, after operation " + time + ", probability " + probability + ": " + e;
			if(mAnomalies.isEmpty())
				e.printStackTrace();
			if(mAnomalies.size() < 5)
				getOriginals().renameTo(new File(mDirectory, "anomaly" + mFailures));
			mAnomalies.add(message);
			return null;
		}
	}

	private void checkTransactions(File file, int lastCommitted, int lastBegun) {
		// If there is no file it is created.
		final int transaction = CrashFiles.check(file, mSize, true);
		if(transaction < lastCommitted || transaction > lastBegun)
			throw new IllegalStateException("Read transaction " + transaction + " instead of " + lastCommitted + " to " + lastBegun);
		if(transaction > lastCommitted)
			++mUnconfirmedCommits;
		if(mRandom.nextInt(4) == 0 && CrashFiles.check(file, mSize, true) != transaction)
			throw new IllegalStateException("The content changed when the file was opened again");
	}

	private void checkCopy(File file, boolean isCopied) throws Exception {
		final File db4oFile = new File(file.getParentFile(), WebOfTrust.DATABASE_FILENAME);
		CrashFiles.copy(new File(new File(mDirectory, "recorded"), WebOfTrust.DATABASE_FILENAME), db4oFile);
		if(!DatabaseMigration.isCopyNeeded(db4oFile, file)) {
			if(CrashFiles.check(file, mSize, false) != 0)
				throw new IllegalStateException("The copy is empty");
			return;
		}
		if(isCopied)
			throw new IllegalStateException("The finished copy is not used");
		if(mUnusedCopies++ % 20 == 0) { // Trying it each time would take too long
			final DatabaseMigration.Result result = DatabaseMigration.copy(CrashFiles.openDb4o(db4oFile), db4oFile, file);
			if(!result.isSuccessful())
				throw new IllegalStateException("Cannot copy it again", result.getError());
			if(DatabaseMigration.isCopyNeeded(db4oFile, file) || CrashFiles.check(file, mSize, false) != 0)
				throw new IllegalStateException("The second copy is wrong");
		}
	}

}
