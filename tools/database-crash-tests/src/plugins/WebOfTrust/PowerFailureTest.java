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
 * It can also simulate that the process is killed while commit() is running, after each of the writes: That is a very short time, so
 * {@link KillTest} rarely hits it. Then everything which was written before is in the files.
 *
 * Arguments: directory, seconds, size (see {@link CrashModel}), the number of transactions or 0 for {@link DatabaseMigration},
 * "power" or "commit", and optionally the seed of a previous run.
 */
final class PowerFailureTest {

	private static final int BLOCK_SIZE = 4096;

	private static final int HEADER_SIZE = 21;

	/** The power failures are simulated in batches of this size, sorted by their time: The files are only created once per
	 *  batch, and then changed. */
	private static final int BATCH_SIZE = 200;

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

	/** What {@link #mOperations} contains during the commits: The numbers of operations after which the process can be killed. Null if
	 *  power failures are simulated. */
	private final List<Integer> mKillTimes;

	private final Random mRandom;

	private final List<Operation> mOperations = new ArrayList<Operation>();

	private final FileChannel mLog;

	private int mFileCount = 0;

	/** The database when the recording begins, it contains the transaction 0. Null if there was none: Then its creation is recorded, too. */
	private final File mTemplate;

	private final List<String> mAnomalies = new ArrayList<String>();

	private int mFailures = 0;

	/** The failures at which the last commit, which had not returned yet, was complete nevertheless. */
	private int mUnconfirmedCommits = 0;

	private int mUnusedCopies = 0;


	public static void main(String[] arguments) throws Exception {
		final File directory = new File(arguments[0], "power-failure" + arguments[3]);
		final long endTime = System.currentTimeMillis() + Integer.parseInt(arguments[1]) * 1000L;
		final long seed = arguments.length > 5 ? Long.parseLong(arguments[5]) : new Random().nextInt(1000000);
		final PowerFailureTest test = new PowerFailureTest(directory, arguments[2], Integer.parseInt(arguments[3]),
			arguments[4].equals("commit"), seed);
		while(System.currentTimeMillis() < endTime)
			test.simulateBatch(endTime);
		System.out.println((test.mKillTimes != null ? "Killed during commit()" : "Power failure test (" + (test.mIsCopy ? "copy" : "write") + ")")
			+ ", size " + arguments[2] + ", seed " + seed
			+ ": failures " + test.mFailures + " at " + test.mOperations.size() + " recorded operations, "
			+ (test.mIsCopy ? "copy not finished " + test.mUnusedCopies : "complete before commit() returned " + test.mUnconfirmedCommits)
			+ ", ANOMALIES " + test.mAnomalies.size());
		for(String anomaly : test.mAnomalies)
			System.out.println("  " + anomaly);
		System.exit(test.mAnomalies.isEmpty() ? 0 : 1);
	}

	private PowerFailureTest(File directory, String size, int transactions, boolean isKill, long seed) throws Exception {
		mDirectory = directory;
		mSize = size;
		mIsCopy = transactions == 0;
		mRandom = new Random(seed);
		final File recorded = new File(directory, "recorded");
		CrashFiles.clear(recorded);
		CrashFiles.clear(new File(directory, "images"));
		CrashFiles.clear(new File(directory, "result"));
		final File log = new File(directory, "log");
		log.delete();
		if(mIsCopy)
			CrashFiles.createDb4o(new File(recorded, WebOfTrust.DATABASE_FILENAME), size);
		mTemplate = isKill ? new File(directory, "template.mv.db") : null;
		if(mTemplate != null) {
			CrashFiles.createH2(mTemplate, size);
			CrashFiles.copy(mTemplate, new File(recorded, CrashFiles.NAME));
		}

		final ProcessBuilder builder = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-Xmx512m",
			"-cp", System.getProperty("java.class.path"), PowerFailureRecorder.class.getName(), recorded.getPath(), size,
			Integer.toString(transactions));
		builder.environment().put("LD_PRELOAD", System.getProperty("filelog"));
		builder.environment().put("FILELOG_DIR", recorded.getPath());
		builder.environment().put("FILELOG", log.getPath());
		if(builder.inheritIO().start().waitFor() != 0)
			throw new IllegalStateException("Recording failed");
		mLog = FileChannel.open(log.toPath());
		readLog(log);
		mKillTimes = isKill ? getKillTimes() : null;
	}

	private List<Integer> getKillTimes() {
		final List<Integer> result = new ArrayList<Integer>();
		final Map<Integer, Integer> commitsByWrites = new TreeMap<Integer, Integer>();
		int writes = -1; // While no commit is running
		for(int i = 0; i < mOperations.size(); ++i) {
			final Operation operation = mOperations.get(i);
			if(operation.mType == 'M' && operation.mText.equals("COMMIT"))
				writes = 0;
			else if(operation.mType == 'M' && writes >= 0) {
				commitsByWrites.merge(writes, 1, Integer::sum);
				writes = -1;
			} else if(operation.mType == 'W' && writes >= 0) {
				++writes;
				result.add(i + 1);
			}
		}
		System.out.println("Number of writes per commit = number of commits: " + commitsByWrites);
		return result;
	}

	private void readLog(File log) throws IOException {
		final Map<Long, Integer> files = new HashMap<Long, Integer>(); // Key = the number in the log
		final Map<String, Integer> names = new HashMap<String, Integer>();
		if(mTemplate != null)
			names.put(CrashFiles.NAME, mFileCount++);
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

	private void simulateBatch(long endTime) throws Exception {
		final int[] times = new int[BATCH_SIZE]; // The number of operations before the failure
		for(int i = 0; i < times.length; ++i) {
			if(mKillTimes != null) {
				times[i] = mKillTimes.get(mRandom.nextInt(mKillTimes.size()));
				continue;
			}
			times[i] = 1 + mRandom.nextInt(mOperations.size());
			// Otherwise most would happen while H2 writes much, but few while it creates, renames and closes files.
			if(mRandom.nextInt(3) == 0) {
				while(times[i] < mOperations.size() && !isNameOperation(mOperations.get(times[i])))
					++times[i];
				times[i] = Math.max(1, Math.min(mOperations.size(), times[i] + mRandom.nextInt(9) - 4));
			}
		}
		Arrays.sort(times);

		// What is on the disk for certain. Each file contains the operations before mDurable[file].
		final RandomAccessFile[] images = new RandomAccessFile[mFileCount];
		final int[] durable = new int[mFileCount];
		for(int i = 0; i < mFileCount; ++i) {
			getImage(i).delete();
			if(i == 0 && mTemplate != null)
				CrashFiles.copy(mTemplate, getImage(i));
			images[i] = new RandomAccessFile(getImage(i), "rw");
		}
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
			if(mKillTimes != null) {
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

			simulate(time, durable, durableNames);
		}
		for(RandomAccessFile image : images)
			image.close();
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

	private void simulate(int time, int[] durable, int durableNames) throws Exception {
		++mFailures;
		final double probability = mRandom.nextInt(3) / 2.0;
		final Map<String, Integer> names = new HashMap<String, Integer>();
		boolean isNameLost = false;
		int lastCommitted = mTemplate != null ? 0 : -1;
		int lastBegun = lastCommitted;
		if(mTemplate != null)
			names.put(CrashFiles.NAME, 0);
		boolean isCopied = false;
		for(int i = 0; i < time; ++i) {
			final Operation operation = mOperations.get(i);
			if(isNameOperation(operation)) {
				isNameLost |= i >= durableNames && mRandom.nextDouble() >= probability; // Then also all later ones
				if(!isNameLost)
					applyToNames(operation, names);
			} else if(operation.mType == 'M') {
				if(operation.mText.startsWith("COMMITTED "))
					lastCommitted = Integer.parseInt(operation.mText.substring(10));
				else if(operation.mText.startsWith("BEGIN "))
					lastBegun = Integer.parseInt(operation.mText.substring(6));
				else
					isCopied = true;
			}
		}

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
			}
		}

		// Checking changes the file.
		final File file = new File(result, CrashFiles.NAME);
		final File original = new File(mDirectory, "original.mv.db");
		if(file.exists())
			CrashFiles.copy(file, original);
		try {
			if(mIsCopy)
				checkCopy(file, isCopied);
			else
				checkTransactions(file, lastCommitted, lastBegun);
		} catch(Exception | Error e) {
			final String message = "Failure after operation " + time + ", probability " + probability + ": " + e;
			if(mAnomalies.isEmpty())
				e.printStackTrace();
			if(mAnomalies.size() < 10 && file.exists())
				CrashFiles.copy(original, new File(mDirectory, "anomaly" + mFailures + ".mv.db"));
			mAnomalies.add(message);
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
