/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.util.HashMap;
import java.util.Map;

import org.h2.mvstore.FileStore;
import org.h2.mvstore.MVStore;

/**
 * Keeps the file of the database small. H2 does not change pages of the file: Each commit writes the
 * new versions of the changed pages as a "chunk", and the space of an old chunk can only be used again
 * when none of its pages is in use anymore. The indices of the Trusts and Scores change random pages,
 * so nearly every chunk keeps a few used pages forever. H2 would copy those to a new chunk, but only
 * in its background thread, which does not exist with WRITE_DELAY=0, see {@link H2Database#SETTINGS}.
 * Without this class the file was up to 100 times larger than its content.
 *
 * This is as safe as a commit: {@link SafeFilePath} ensures that the copies are on the disk before
 * something overwrites the old pages.
 */
final class FileCompactor {

	/** With 50, the file is about 2 to 3 times larger than its content. More costs more writes. */
	private static final int MIN_USED_PERCENT = 50;

	/** Limits the duration of {@link #compactAfterCommit()}. In bytes. */
	private static final int MAX_COPIED_SIZE = 4 * 1024 * 1024;

	private final MVStore mStore;

	FileCompactor(MVStore store) {
		mStore = store;
	}

	/**
	 * Copies the used pages of the chunks which have the fewest, if too much of the file is unused. The
	 * space of these chunks is used again after the next commit.
	 */
	void compactAfterCommit() {
		// The second check is needed because the pages which an open snapshot uses cannot be replaced:
		// Without it, each commit would copy pages in vain until the snapshot is closed.
		if(mStore.getFileStore().getChunksFillRate() < MIN_USED_PERCENT
				&& getFillRateOfReplaceableChunks() < MIN_USED_PERCENT
				&& mStore.compact(MIN_USED_PERCENT, MAX_COPIED_SIZE))
			mStore.commit();
	}

	/** Excludes the chunks of which all pages are used, or none. */
	private int getFillRateOfReplaceableChunks() {
		final Map<String, String> info = new HashMap<String, String>();
		mStore.getFileStore().populateInfo(info::put);
		return Integer.parseInt(info.get("info.CHUNKS_FILL_RATE_RW"));
	}

	/** @return True if the file would become much smaller by copying its content to a new file. */
	boolean isMostlyUnused() {
		final FileStore<?> file = mStore.getFileStore();
		return file.getFillRate() * file.getChunksFillRate() < MIN_USED_PERCENT * 100;
	}

}
