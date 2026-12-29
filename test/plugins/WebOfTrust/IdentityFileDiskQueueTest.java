/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.IdentityFileQueue.IdentityFileQueueStatistics;
import plugins.WebOfTrust.IdentityFileQueue.IdentityFileStream;
import plugins.WebOfTrust.IdentityFileQueue.IdentityFileStreamWrapper;
import plugins.WebOfTrust.util.jobs.BackgroundJob;
import freenet.keys.FreenetURI;
import freenet.support.io.FileUtil;

/**
 * Tests {@link IdentityFileDiskQueue} on its own, i.e. without a {@link WebOfTrust} and without
 * an {@link IdentityFileProcessor}.
 *
 * {@link IdentityFileQueueTest} tests it in combination with the processor and the
 * {@link XMLTransformer}. */
public final class IdentityFileDiskQueueTest extends AbstractJUnit4BaseTest {

	private File mQueueParentDir;

	private IdentityFileDiskQueue mQueue;

	/** {@link Identity#getRequestURI()} of an Identity, with edition 0. */
	private FreenetURI mURI;

	/** Counts calls to {@link BackgroundJob#triggerExecution()}. */
	private static final class CountingJob implements BackgroundJob {
		final AtomicInteger mTriggered = new AtomicInteger(0);

		@Override public void triggerExecution() { mTriggered.incrementAndGet(); }
		@Override public void terminate() { }
		@Override public boolean isTerminated() { return false; }
		@Override public void waitForTermination(long timeoutMillis) { }
	}


	@Before public void setUp() throws IOException {
		mQueueParentDir = mTempFolder.newFolder();
		mQueue = new IdentityFileDiskQueue(mQueueParentDir);
		mURI = Identity.testAndNormalizeRequestURI(getRandomRequestURI());
	}

	private IdentityFileStream newStream(FreenetURI uri, long edition) {
		return new IdentityFileStream(uri.setSuggestedEdition(edition),
			new ByteArrayInputStream(xml(edition)));
	}

	/** The content of a file of the given edition. The queue does not parse it so it needn't be
	 *  valid XML. */
	private static byte[] xml(long edition) {
		return ("<edition>" + edition + "</edition>").getBytes(XMLTransformer.XML_CHARSET);
	}

	private static byte[] readFully(IdentityFileStreamWrapper w) throws IOException {
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		FileUtil.copy(w.getIdentityFileStream().mXMLInputStream, bos, -1);
		return bos.toByteArray();
	}

	private File queueDir() {
		return new File(new File(mQueueParentDir, "IdentityFileQueue"), "Queued");
	}

	private File processingDir() {
		return new File(new File(mQueueParentDir, "IdentityFileQueue"), "Processing");
	}

	@Test public void testAddPollClose() throws IOException {
		CountingJob handler = new CountingJob();
		mQueue.registerEventHandler(handler);
		// Empty queue: Registering must not trigger the handler.
		assertEquals(0, handler.mTriggered.get());

		assertFalse(mQueue.containsAnyEditionOf(mURI));
		assertNull(mQueue.poll());

		mQueue.add(newStream(mURI, 3));
		assertEquals(1, handler.mTriggered.get());
		assertEquals(1, mQueue.getSize());
		assertEquals(1, queueDir().listFiles().length);
		assertTrue(mQueue.containsAnyEditionOf(mURI));
		assertTrue(mQueue.containsAnyEditionOf(mURI.setSuggestedEdition(17)));
		assertFalse(mQueue.containsAnyEditionOf(
			Identity.testAndNormalizeRequestURI(getRandomRequestURI())));

		IdentityFileQueueStatistics s = mQueue.getStatistics();
		assertEquals(1, s.mTotalQueuedFiles);
		assertEquals(1, s.mQueuedFiles);
		assertEquals(0, s.mProcessingFiles);
		assertEquals(0, s.mFinishedFiles);
		assertEquals(0, s.mDeduplicatedFiles);
		assertEquals(0, s.mFailedFiles);
		assertEquals(0, s.mLeftoverFilesOfLastSession);
		// Initial entry plus one for the add()
		assertEquals(2, s.mTimesOfQueuing.size());

		IdentityFileStreamWrapper w = mQueue.poll();
		assertNotNull(w);
		assertEquals(mURI.setSuggestedEdition(3), w.getIdentityFileStream().mURI);
		assertArrayEquals(xml(3), readFully(w));

		// While being processed the file is in the processing dir and still counts as contained.
		assertEquals(0, mQueue.getSize());
		assertEquals(0, queueDir().listFiles().length);
		assertEquals(1, processingDir().listFiles().length);
		assertTrue(mQueue.containsAnyEditionOf(mURI));
		s = mQueue.getStatistics();
		assertEquals(0, s.mQueuedFiles);
		assertEquals(1, s.mProcessingFiles);

		w.close();
		w.close(); // Must be safe against multiple calls.
		assertEquals(0, processingDir().listFiles().length);
		assertFalse(mQueue.containsAnyEditionOf(mURI));
		s = mQueue.getStatistics();
		assertEquals(1, s.mTotalQueuedFiles);
		assertEquals(0, s.mQueuedFiles);
		assertEquals(0, s.mProcessingFiles);
		assertEquals(1, s.mFinishedFiles);

		assertNull(mQueue.poll());
		// Polling and closing doesn't trigger the handler.
		assertEquals(1, handler.mTriggered.get());
	}

	@Test public void testAddDeduplicates() throws IOException {
		mQueue.add(newStream(mURI, 5));

		// An older edition must not replace the queued newer one.
		mQueue.add(newStream(mURI, 4));
		assertEquals(1, mQueue.getSize());
		IdentityFileQueueStatistics s = mQueue.getStatistics();
		assertEquals(2, s.mTotalQueuedFiles);
		assertEquals(1, s.mQueuedFiles);
		assertEquals(1, s.mDeduplicatedFiles);

		// The same edition replaces the queued one, see the comment in add().
		mQueue.add(newStream(mURI, 5));
		s = mQueue.getStatistics();
		assertEquals(3, s.mTotalQueuedFiles);
		assertEquals(1, s.mQueuedFiles);
		assertEquals(2, s.mDeduplicatedFiles);

		// A newer edition replaces the queued older one.
		mQueue.add(newStream(mURI, 6));
		s = mQueue.getStatistics();
		assertEquals(4, s.mTotalQueuedFiles);
		assertEquals(1, s.mQueuedFiles);
		assertEquals(3, s.mDeduplicatedFiles);

		// Files of other Identitys are not affected.
		FreenetURI otherURI = Identity.testAndNormalizeRequestURI(getRandomRequestURI());
		mQueue.add(newStream(otherURI, 1));
		assertEquals(2, mQueue.getSize());

		IdentityFileStreamWrapper w1 = mQueue.poll();
		byte[] data1 = readFully(w1);
		FreenetURI uri1 = w1.getIdentityFileStream().mURI;
		w1.close();
		IdentityFileStreamWrapper w2 = mQueue.poll();
		byte[] data2 = readFully(w2);
		FreenetURI uri2 = w2.getIdentityFileStream().mURI;
		w2.close();
		assertNull(mQueue.poll());

		// poll() doesn't guarantee any order.
		if(!uri1.equals(mURI.setSuggestedEdition(6))) {
			FreenetURI uriTemp = uri1; uri1 = uri2; uri2 = uriTemp;
			byte[] dataTemp = data1; data1 = data2; data2 = dataTemp;
		}
		assertEquals(mURI.setSuggestedEdition(6), uri1);
		assertArrayEquals(xml(6), data1);
		assertEquals(otherURI.setSuggestedEdition(1), uri2);
		assertArrayEquals(xml(1), data2);

		s = mQueue.getStatistics();
		assertEquals(5, s.mTotalQueuedFiles);
		assertEquals(0, s.mQueuedFiles);
		assertEquals(2, s.mFinishedFiles);
		assertEquals(3, s.mDeduplicatedFiles);
	}

	/** A newer edition downloaded while an older one is being processed must be queued, and
	 *  closing the older one must not delete it. */
	@Test public void testAddWhileProcessing() throws IOException {
		mQueue.add(newStream(mURI, 1));
		IdentityFileStreamWrapper w = mQueue.poll();

		mQueue.add(newStream(mURI, 2));
		assertEquals(1, mQueue.getSize());
		w.close();
		assertEquals(1, mQueue.getSize());

		w = mQueue.poll();
		assertEquals(mURI.setSuggestedEdition(2), w.getIdentityFileStream().mURI);
		w.close();

		IdentityFileQueueStatistics s = mQueue.getStatistics();
		assertEquals(2, s.mTotalQueuedFiles);
		assertEquals(2, s.mFinishedFiles);
		assertEquals(0, s.mDeduplicatedFiles);
	}

	/** Queued files and the statistics are preserved across restarts. */
	@Test public void testRestart() throws IOException {
		try {
			mQueue.getStatisticsOfLastSession();
			fail("There was no previous session");
		} catch(IOException e) {}

		FreenetURI otherURI = Identity.testAndNormalizeRequestURI(getRandomRequestURI());
		mQueue.add(newStream(mURI, 1));
		mQueue.add(newStream(otherURI, 1));
		IdentityFileStreamWrapper w = mQueue.poll();
		w.close();
		mQueue.stop();

		IdentityFileDiskQueue restarted = new IdentityFileDiskQueue(mQueueParentDir);
		IdentityFileQueueStatistics last = restarted.getStatisticsOfLastSession();
		assertEquals(2, last.mTotalQueuedFiles);
		assertEquals(1, last.mQueuedFiles);
		assertEquals(1, last.mFinishedFiles);

		IdentityFileQueueStatistics s = restarted.getStatistics();
		assertEquals(1, s.mQueuedFiles);
		assertEquals(1, s.mTotalQueuedFiles);
		assertEquals(1, s.mLeftoverFilesOfLastSession);
		assertEquals(0, s.mFinishedFiles);

		// The leftover file triggers the event handler as soon as it is registered.
		CountingJob handler = new CountingJob();
		restarted.registerEventHandler(handler);
		assertEquals(1, handler.mTriggered.get());

		try {
			restarted.registerEventHandler(new CountingJob());
			fail("Only one event handler is supported");
		} catch(UnsupportedOperationException e) {}

		w = restarted.poll();
		assertNotNull(w);
		w.close();
		assertNull(restarted.poll());
		restarted.stop();
	}

	private List<IdentityFileStreamWrapper> pollSeveral(int maxFiles, int expectedFiles) {
		List<IdentityFileStreamWrapper> result = mQueue.poll(maxFiles);
		assertEquals(expectedFiles, result.size());
		assertEquals(expectedFiles, mQueue.getStatistics().mProcessingFiles);
		assertEquals(expectedFiles, processingDir().listFiles().length);
		return result;
	}

	@Test public void testPollSeveral() throws IOException {
		pollSeveral(3, 0);
		for(int i = 0; i < 5; ++i)
			mQueue.add(newStream(Identity.testAndNormalizeRequestURI(getRandomRequestURI()), i));

		List<Long> editions = new ArrayList<Long>();
		for(int expected : new int[] { 3, 2 }) {
			for(IdentityFileStreamWrapper w : pollSeveral(3, expected)) {
				FreenetURI uri = w.getIdentityFileStream().mURI;
				editions.add(uri.getEdition());
				assertArrayEquals(xml(uri.getEdition()), readFully(w));
				assertTrue(mQueue.containsAnyEditionOf(uri));
				w.close();
				assertFalse(mQueue.containsAnyEditionOf(uri));
			}
		}
		Collections.sort(editions);
		assertEquals(Arrays.asList(0L, 1L, 2L, 3L, 4L), editions);
		assertEquals(5, mQueue.getStatistics().mFinishedFiles);
		pollSeveral(3, 0);
	}

	/** Together the files must not need more memory than the largest possible one. */
	@Test public void testPollSeveralLimitsBytes() throws IOException {
		for(int size : new int[] { 1, 1, XMLTransformer.MAX_IDENTITY_XML_BYTE_SIZE }) {
			mQueue.add(new IdentityFileStream(
				Identity.testAndNormalizeRequestURI(getRandomRequestURI()),
				new ByteArrayInputStream(new byte[size])));
		}
		int files = 0;
		for(List<IdentityFileStreamWrapper> polled;
				!(polled = mQueue.poll(IdentityFileQueue.MAX_POLLED_FILES)).isEmpty(); ) {
			int bytes = 0;
			for(IdentityFileStreamWrapper w : polled) {
				bytes += readFully(w).length;
				w.close();
				++files;
			}
			assertTrue(bytes <= XMLTransformer.MAX_IDENTITY_XML_BYTE_SIZE);
		}
		assertEquals(3, files);
	}

	@Test public void testReturnToQueue() throws IOException {
		FreenetURI otherURI = Identity.testAndNormalizeRequestURI(getRandomRequestURI());
		mQueue.add(newStream(mURI, 1));
		mQueue.add(newStream(otherURI, 1));
		List<IdentityFileStreamWrapper> polled = pollSeveral(2, 2);
		mQueue.add(newStream(otherURI, 2)); // Is kept instead of edition 1
		for(IdentityFileStreamWrapper w : polled) {
			w.returnToQueue();
			w.returnToQueue();
			w.close(); // Must not delete it anymore
		}
		assertEquals(2, mQueue.getSize());
		IdentityFileQueueStatistics s = mQueue.getStatistics();
		assertEquals(3, s.mTotalQueuedFiles);
		assertEquals(0, s.mProcessingFiles);
		assertEquals(0, s.mFinishedFiles);
		assertEquals(1, s.mDeduplicatedFiles);

		for(IdentityFileStreamWrapper w : pollSeveral(2, 2)) {
			FreenetURI uri = w.getIdentityFileStream().mURI;
			assertEquals(uri.equalsKeypair(mURI) ? 1 : 2, uri.getEdition());
			w.close();
			w.returnToQueue(); // Too late
		}
		assertEquals(0, mQueue.getSize());
	}

	/**
	 * If the node is killed while files are being processed then nobody knows whether their
	 * import was committed, so they must be queued again: Importing one twice does no harm. */
	@Test public void testFilesInProcessingAreQueuedAgainAfterCrash() throws IOException {
		mQueue.add(newStream(mURI, 1));
		assertNotNull(mQueue.poll());
		// No close() and no stop(): The node was killed.

		IdentityFileDiskQueue restarted = new IdentityFileDiskQueue(mQueueParentDir);
		assertEquals(0, processingDir().listFiles().length);
		assertEquals(1, restarted.getSize());
		IdentityFileQueueStatistics s = restarted.getStatistics();
		assertEquals(1, s.mTotalQueuedFiles);
		assertEquals(1, s.mLeftoverFilesOfLastSession);
		IdentityFileStreamWrapper w = restarted.poll();
		assertEquals(mURI.setSuggestedEdition(1), w.getIdentityFileStream().mURI);
		assertArrayEquals(xml(1), readFully(w));
		w.close();
		assertNull(restarted.poll());
	}

	/** Same, if another edition was downloaded during the processing: The higher one is kept. */
	@Test public void testFilesInProcessingAreDeduplicatedAfterCrash() throws IOException {
		FreenetURI otherURI = Identity.testAndNormalizeRequestURI(getRandomRequestURI());
		mQueue.add(newStream(mURI, 1));
		assertNotNull(mQueue.poll());
		mQueue.add(newStream(mURI, 2));

		mQueue = new IdentityFileDiskQueue(mQueueParentDir);
		assertEquals(1, mQueue.getSize());
		IdentityFileStreamWrapper w = mQueue.poll();
		assertEquals(mURI.setSuggestedEdition(2), w.getIdentityFileStream().mURI);
		w.close();

		mQueue.add(newStream(otherURI, 4));
		assertNotNull(mQueue.poll());
		mQueue.add(newStream(otherURI, 3));

		mQueue = new IdentityFileDiskQueue(mQueueParentDir);
		assertEquals(1, mQueue.getSize());
		w = mQueue.poll();
		assertEquals(otherURI.setSuggestedEdition(4), w.getIdentityFileStream().mURI);
		assertArrayEquals(xml(4), readFully(w));
		w.close();
	}

	/** A damaged file must not prevent WoT from starting. */
	@Test public void testDamagedFileInProcessingIsDeletedAfterCrash() throws IOException {
		mQueue.add(newStream(mURI, 1));
		assertNotNull(mQueue.poll());
		mQueue.add(newStream(mURI, 2));
		FileUtil.writeTo(new ByteArrayInputStream(new byte[] { 1, 2, 3 }),
			processingDir().listFiles()[0]);

		mQueue = new IdentityFileDiskQueue(mQueueParentDir);
		assertEquals(0, processingDir().listFiles().length);
		assertEquals(1, mQueue.getSize());
		IdentityFileStreamWrapper w = mQueue.poll();
		assertEquals(mURI.setSuggestedEdition(2), w.getIdentityFileStream().mURI);
		w.close();
	}

	/**
	 * Downloaders may call add() after WoT has called stop() upon the queue: WoT stops them in
	 * parallel, and fred can call download callbacks after cancelling (issue #6).
	 * The file must be ignored without throwing. */
	@Test public void testAddAfterStop() throws IOException {
		mQueue.add(newStream(mURI, 1));
		mQueue.stop();
		
		mQueue.add(newStream(mURI, 2));
		assertEquals(1, mQueue.getSize());
		IdentityFileQueueStatistics s = mQueue.getStatistics();
		assertEquals(1, s.mTotalQueuedFiles);
		assertEquals(0, s.mDeduplicatedFiles);
		assertEquals(0, s.mFailedFiles);
		
		IdentityFileStreamWrapper w = mQueue.poll();
		assertEquals(mURI.setSuggestedEdition(1), w.getIdentityFileStream().mURI);
		w.close();
		
		IdentityFileQueueStatistics last
			= new IdentityFileDiskQueue(mQueueParentDir).getStatisticsOfLastSession();
		assertEquals(1, last.mTotalQueuedFiles);
		
		// stop() may be called multiple times, e.g. WebOfTrust.terminateSubsystemThreads() and
		// then WebOfTrust.terminate().
		mQueue.stop();
	}

	/** After stop() the directory of the queue may have been deleted, e.g. by unit tests, or
	 *  be used by a new instance of the queue. add() must not touch it. */
	@Test public void testAddAfterStopAndDeletion() throws IOException {
		mQueue.add(newStream(mURI, 1));
		mQueue.stop();
		
		File dataDir = new File(mQueueParentDir, "IdentityFileQueue");
		assertTrue(FileUtil.removeAll(dataDir));
		mQueue.add(newStream(mURI, 2));
		assertFalse(dataDir.exists());
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return null;
	}
}
