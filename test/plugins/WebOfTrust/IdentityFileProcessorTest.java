/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.IdentityFileQueue.IdentityFileQueueStatistics;
import plugins.WebOfTrust.IdentityFileQueue.IdentityFileStream;
import plugins.WebOfTrust.XMLTransformer.BatchResult;
import plugins.WebOfTrust.XMLTransformer.ParsedIdentityFile;
import plugins.WebOfTrust.database.DatabaseListener;
import plugins.WebOfTrust.tnr.IdentityXml;
import freenet.keys.FreenetURI;
import freenet.support.io.FileUtil;

/**
 * Tests how {@link IdentityFileProcessor} distributes the files of a long queue to transactions, and
 * when the files leave the {@link IdentityFileDiskQueue}. What an import does is tested by
 * {@link plugins.WebOfTrust.tnr.fcp.BatchImportTest}. */
public final class IdentityFileProcessorTest extends AbstractJUnit4BaseTest {

	private static final int LONG_QUEUE = IdentityFileProcessor.LONG_QUEUE_FILES;

	private WebOfTrust mWoT;

	private File mQueueParentDir;

	private IdentityFileDiskQueue mQueue;

	private IdentityFileProcessor mProcessor;

	/** Each is trusted by an {@link OwnIdentity}. */
	private final List<String> mPublishers = new ArrayList<String>();

	/** Counts what was stored in each transaction. */
	private class Recorder implements DatabaseListener {
		/** The {@link Identity#getID()} of the publishers of the files. */
		final Set<String> mFiles = new HashSet<String>();
		int mTrusts = 0;
		final List<Integer> mFilesOfTransactions = new ArrayList<Integer>();

		@Override public void beforeStore(Object object) {
			if(object instanceof Trust)
				++mTrusts;
			if(object instanceof Identity
				&& ((Identity)object).getCurrentEditionFetchState() != FetchState.NotFetched) {
				mFiles.add(((Identity)object).getID());
				onPublisherStored(mFiles.size());
			}
		}

		void onPublisherStored(int files) { }

		@Override public void afterCommit() {
			mFilesOfTransactions.add(mFiles.size());
			mFiles.clear();
			mTrusts = 0;
		}
	}

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		mQueueParentDir = mTempFolder.newFolder();
		mQueue = new IdentityFileDiskQueue(mQueueParentDir);
		mProcessor = new IdentityFileProcessor(mQueue, null, mWoT.getXMLTransformer());
		OwnIdentity own = mWoT.createOwnIdentity(getRandomInsertURI(), "Own", true, null);
		for(int i = 0; i < LONG_QUEUE; ++i) {
			Identity publisher = mWoT.addIdentity(getRandomRequestURI().toString());
			mWoT.setTrust(own, publisher, (byte)100, "");
			mPublishers.add(publisher.getRequestURI().toString());
		}
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private void addFile(int publisher, IdentityXml xml) throws Exception {
		mQueue.add(new IdentityFileStream(
			new FreenetURI(IdentityXml.uriWithEdition(mPublishers.get(publisher), 1)),
			new ByteArrayInputStream(xml.toXml().getBytes(XMLTransformer.XML_CHARSET))));
	}

	private void addFiles(int count, int trustsPerFile) throws Exception {
		List<String> trustees = new ArrayList<String>();
		for(int i = 0; i < trustsPerFile; ++i)
			trustees.add(getRandomRequestURI().toString());
		for(int i = 0; i < count; ++i) {
			IdentityXml xml = new IdentityXml("Publisher", true);
			for(String trustee : trustees)
				xml.trust(trustee, 0, 1, "");
			addFile(i, xml);
		}
	}

	private int getFetchedAmount() throws Exception {
		int result = 0;
		for(String uri : mPublishers) {
			if(mWoT.getIdentityByURI(uri).getCurrentEditionFetchState() == FetchState.Fetched)
				++result;
		}
		return result;
	}

	private void assertQueue(int queued, int finished) {
		IdentityFileQueueStatistics queue = mQueue.getStatistics();
		assertEquals(queued, queue.mQueuedFiles);
		assertEquals(0, queue.mProcessingFiles);
		assertEquals(finished, queue.mFinishedFiles);
	}

	private Recorder record(Recorder recorder) {
		mWoT.getDatabase().addListener(recorder);
		return recorder;
	}

	/** In normal operation nothing must change: Each file is committed at once. */
	@Test public void testShortQueue() throws Exception {
		addFiles(LONG_QUEUE - 1, 1);
		Recorder recorder = record(new Recorder());
		mProcessor.processQueue();
		assertEquals(Collections.nCopies(LONG_QUEUE - 1, 1),
			recorder.mFilesOfTransactions);
		assertEquals(LONG_QUEUE - 1, getFetchedAmount());
		assertQueue(0, LONG_QUEUE - 1);
	}

	@Test public void testLongQueue() throws Exception {
		addFiles(LONG_QUEUE, 1);
		Recorder recorder = record(new Recorder());
		mProcessor.processQueue();
		// How many depends on the speed of the computer, see XMLTransformer.MAX_BATCH_MILLIS.
		assertTrue(recorder.mFilesOfTransactions.toString(),
			recorder.mFilesOfTransactions.size() < LONG_QUEUE);
		assertEquals(LONG_QUEUE,
			recorder.mFilesOfTransactions.stream().mapToInt(files -> files).sum());
		assertEquals(LONG_QUEUE, getFetchedAmount());
		assertQueue(0, LONG_QUEUE);

		IdentityFileProcessor.Statistics statistics = mProcessor.getStatistics();
		assertEquals(LONG_QUEUE, statistics.mProcessedFiles);
		assertEquals(0, statistics.mFailedFiles);
		assertTrue(statistics.mProcessingTimeNanoseconds > 0);
	}

	/** A transaction must not be larger than the one of the largest possible file. */
	@Test public void testLimitOfTrustsPerTransaction() throws Exception {
		final int trustsPerFile = 200;
		addFiles(LONG_QUEUE, trustsPerFile);
		Recorder recorder = record(new Recorder() {
			@Override void onPublisherStored(int files) {
				assertTrue("" + mTrusts,
					mTrusts <= XMLTransformer.MAX_IDENTITY_XML_TRUSTEE_AMOUNT);
			}
		});
		mProcessor.processQueue();
		assertTrue(recorder.mFilesOfTransactions.size() >= LONG_QUEUE / 2);
		assertEquals(LONG_QUEUE * trustsPerFile + LONG_QUEUE, mWoT.getAllTrusts().size());
		assertQueue(0, LONG_QUEUE);
	}

	private ParsedIdentityFile parse(String uri, String xml) throws Exception {
		return mWoT.getXMLTransformer().parseIdentityFile(
			new FreenetURI(IdentityXml.uriWithEdition(uri, 1)),
			new ByteArrayInputStream(xml.getBytes(XMLTransformer.XML_CHARSET)));
	}

	/** @return The XML of a trust list whose last entry is the given one. */
	private String trustList(String trustee, int value, String comment) {
		return new IdentityXml("Publisher", true)
			.trust(mPublishers.get(LONG_QUEUE - 1), 0, 1, "").trust(trustee, 0, value, comment)
			.toXml();
	}

	/** The import of these commits something else than usual, or it is known before that it fails.
	 *  So the transaction must end before them instead of being rolled back, and the caller must be
	 *  told to import them separately. */
	@Test public void testFilesWhichNeedTheirOwnTransaction() throws Exception {
		final String xml = new IdentityXml("Publisher", true).toXml();
		final OwnIdentity own = mWoT.createOwnIdentity(getRandomInsertURI(), "Own2", true, null);
		final List<ParsedIdentityFile> specialFiles = Arrays.asList(
			parse(own.getRequestURI().toString(), xml),
			parse(mPublishers.get(0), "This is no XML"),
			parse(getRandomRequestURI().toString(), xml), // Unknown identity
			parse(mPublishers.get(0), trustList(mPublishers.get(1), 101, "")),
			parse(mPublishers.get(0), trustList(mPublishers.get(0), 1, "")), // Trusts itself
			parse(mPublishers.get(0), trustList(mPublishers.get(1), 1,
				String.join("", Collections.nCopies(Trust.MAX_TRUST_COMMENT_LENGTH + 1, "x")))),
			parse(mPublishers.get(0), trustList("KSK@invalid", 1, "")));
		for(int i = 0; i < specialFiles.size(); ++i) {
			final List<ParsedIdentityFile> files = Arrays.asList(
				parse(mPublishers.get(i + 1), xml), specialFiles.get(i));
			BatchResult result = mWoT.getXMLTransformer().importIdentities(files);
			assertTrue(result.mIsImported);
			assertEquals(1, result.mFiles);
			assertEquals(i + 1, getFetchedAmount());

			result = mWoT.getXMLTransformer().importIdentities(files.subList(1, 2));
			assertFalse(result.mIsImported);
			assertEquals(1, result.mFiles);
		}
		assertEquals(FetchState.NotFetched, mWoT.getIdentityByURI(mPublishers.get(0))
			.getCurrentEditionFetchState());
	}

	/** If the node is killed before the commit, all files of the transaction must still exist. */
	@Test public void testFilesLeaveQueueAfterCommit() throws Exception {
		addFiles(LONG_QUEUE, 1);
		final List<Integer> filesAfterCrash = new ArrayList<Integer>();
		record(new Recorder() {
			int mCommittedFiles = 0;

			@Override public void afterCommit() {
				// The state of the disk if the node is killed right now, or just before.
				try {
					File copy = mTempFolder.newFolder();
					copyDirectory(mQueueParentDir, copy);
					filesAfterCrash.add(new IdentityFileDiskQueue(copy).getSize()
						+ mCommittedFiles);
				} catch(IOException e) {
					throw new RuntimeException(e);
				}
				mCommittedFiles += mFiles.size();
				super.afterCommit();
			}
		});
		mProcessor.processQueue();
		assertFalse(filesAfterCrash.isEmpty());
		for(int files : filesAfterCrash)
			assertEquals(LONG_QUEUE, files);
		assertQueue(0, LONG_QUEUE);
	}

	private static void copyDirectory(File from, File to) throws IOException {
		for(File file : from.listFiles()) {
			File target = new File(to, file.getName());
			if(file.isDirectory()) {
				assertTrue(target.mkdir());
				copyDirectory(file, target);
			} else
				assertTrue(FileUtil.copyFile(file, target));
		}
	}

	/** What was imported must be committed, the rest must stay in the queue.
	 *  The thread is not interrupted here, because H2 can clear that, see
	 *  {@link IdentityFileProcessor#mIsTerminating}. */
	@Test public void testTerminate() throws Exception {
		addFiles(LONG_QUEUE, 200); // Two files per transaction
		record(new Recorder() {
			@Override void onPublisherStored(int files) {
				if(mFilesOfTransactions.isEmpty())
					mProcessor.terminate();
			}
		});
		mProcessor.processQueue();
		int fetched = getFetchedAmount();
		assertTrue("" + fetched, fetched == 1 || fetched == 2);
		assertQueue(LONG_QUEUE - fetched, fetched);

		mProcessor = new IdentityFileProcessor(mQueue, null, mWoT.getXMLTransformer());
		mProcessor.processQueue();
		assertEquals(LONG_QUEUE, getFetchedAmount());
		assertQueue(0, LONG_QUEUE);
	}

	/** Processing must pause then. The other files must stay in the queue. */
	@Test public void testOutOfMemory() throws Exception {
		addFiles(LONG_QUEUE, 1);
		record(new Recorder() {
			int mErrors = 0;

			@Override void onPublisherStored(int files) {
				// First for the transaction of several files, then for the one of the first file
				if(mErrors < 2) {
					++mErrors;
					mFiles.clear();
					throw new OutOfMemoryError("Test");
				}
			}
		});
		mProcessor.processQueue();
		assertEquals(1, mProcessor.getStatistics().mFailedFiles);
		assertEquals(0, getFetchedAmount());
		assertQueue(LONG_QUEUE - 1, 1);

		mProcessor.processQueue();
		assertEquals(LONG_QUEUE - 1, getFetchedAmount());
		assertQueue(0, LONG_QUEUE);
	}

}
