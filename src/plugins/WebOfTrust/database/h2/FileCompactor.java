/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.h2.mvstore.FileStore;
import org.h2.mvstore.MVStore;

/**
 * Keeps the file of the database small. H2 does not change pages of the file: Each commit writes the
 * new versions of the changed pages as a "chunk", and the space of an old chunk can only be used again
 * when none of its pages is in use anymore. The indices of the Trusts and Scores change random pages,
 * so nearly every chunk keeps a few used pages forever. H2 would copy those to a new chunk, but only
 * in its background thread, which does not exist with WRITE_DELAY=0, see {@link H2Database#SETTINGS}.
 * Without this class the file was up to 30 times larger than its content.
 *
 * This is as safe as a commit: {@link SafeFilePath} ensures that the copies are on the disk before
 * something overwrites the old pages.
 */
final class FileCompactor {

	/** With this, the file is about 2 times larger than its content. More costs more writes. */
	private static final int MIN_USED_PERCENT = 75;

	/** How many bytes are copied at once, if possible. */
	private static final int MIN_COPIED_SIZE = 4 * 1024 * 1024;

	/**
	 * H2 can only copy all used pages of a chunk at once. The chunks of a large transaction contain what
	 * needs 20 MB of memory, see {@link MVStore#getAutoCommitMemory()}.
	 */
	private static final int MAX_COPIED_SIZE = 64 * 1024 * 1024;

	private final MVStore mStore;

	/** The version of the database whose pages were replaced by the last call of {@link #copyPages()}. */
	private long mReplacedVersion = -1;

	FileCompactor(MVStore store) {
		mStore = store;
	}

	/**
	 * Copies the used pages of the chunks which have the fewest, until enough of the file is used. The
	 * space of these chunks is used again after the next commit.
	 *
	 * @param maxDurationMs It can take a little longer. The next call continues.
	 */
	void compact(long maxDurationMs) {
		final long start = System.nanoTime();
		while(isCompactionNeeded() && copyPages()) {
			if(System.nanoTime() - start > TimeUnit.MILLISECONDS.toNanos(maxDurationMs))
				break;
		}
	}

	private boolean isCompactionNeeded() {
		if(mStore.getFileStore().getChunksFillRate() >= MIN_USED_PERCENT)
			return false;
		final Map<String, String> info = new HashMap<String, String>();
		mStore.populateInfo(info::put);
		// While a snapshot is open which can read the pages which were replaced the last time, their space
		// cannot be used again. Copying even more would only make the file larger.
		return Long.parseLong(info.get("info.OLDEST_VERS_TO_KEEP")) > mReplacedVersion
			// The chunks of which some pages are used. The space of the others is used again anyway.
			&& Integer.parseInt(info.get("info.CHUNKS_FILL_RATE_RW")) < MIN_USED_PERCENT;
	}

	/** @return False if nothing can be copied. */
	private boolean copyPages() {
		final long version = mStore.getCurrentVersion();
		for(int size = MIN_COPIED_SIZE; size <= MAX_COPIED_SIZE; size *= 2) {
			if(mStore.compact(MIN_USED_PERCENT, size)) {
				mStore.commit();
				mReplacedVersion = version;
				return true;
			}
		}
		return false;
	}

	/** @return How many percent of the file contain pages which are used. */
	int getUsedPercent() {
		final FileStore<?> file = mStore.getFileStore();
		return file.getFillRate() * file.getChunksFillRate() / 100;
	}

}
