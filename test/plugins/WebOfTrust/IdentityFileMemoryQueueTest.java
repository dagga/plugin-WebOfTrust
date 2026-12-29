/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;

import org.junit.Test;

import plugins.WebOfTrust.IdentityFileQueue.IdentityFileQueueStatistics;
import plugins.WebOfTrust.IdentityFileQueue.IdentityFileStream;
import plugins.WebOfTrust.IdentityFileQueue.IdentityFileStreamWrapper;

/** Tests {@link IdentityFileMemoryQueue#poll(int)}. See {@link IdentityFileQueueTest} for the rest. */
public final class IdentityFileMemoryQueueTest extends AbstractJUnit4BaseTest {

	private final IdentityFileMemoryQueue mQueue = new IdentityFileMemoryQueue();

	private void addFile(long edition, int size) throws IOException {
		mQueue.add(new IdentityFileStream(
			Identity.testAndNormalizeRequestURI(getRandomRequestURI()).setSuggestedEdition(edition),
			new ByteArrayInputStream(new byte[size])));
	}

	private void assertEditions(List<IdentityFileStreamWrapper> files, long... editions) {
		assertEquals(editions.length, files.size());
		for(int i = 0; i < editions.length; ++i)
			assertEquals(editions[i], files.get(i).getIdentityFileStream().mURI.getEdition());
	}

	@Test public void testPollSeveral() throws IOException {
		assertTrue(mQueue.poll(3).isEmpty());
		for(int i = 0; i < 5; ++i)
			addFile(i, 1);

		List<IdentityFileStreamWrapper> files = mQueue.poll(3);
		assertEditions(files, 0, 1, 2);
		files.get(0).close();
		// As IdentityFileProcessor does it: Backwards, which restores the order.
		for(int i = 2; i >= 0; --i) {
			files.get(i).returnToQueue(); // Does nothing for the closed one
			files.get(i).returnToQueue();
		}
		IdentityFileQueueStatistics statistics = mQueue.getStatistics();
		assertEquals(4, statistics.mQueuedFiles);
		assertEquals(1, statistics.mFinishedFiles);

		assertEditions(mQueue.poll(3), 1, 2, 3);
		assertEditions(mQueue.poll(3), 4);
		assertTrue(mQueue.poll(3).isEmpty());
		assertEquals(5, mQueue.getStatistics().mFinishedFiles);
	}

	/** Together the files must not need more memory than the largest possible one. */
	@Test public void testPollSeveralLimitsBytes() throws IOException {
		addFile(0, 1);
		addFile(1, XMLTransformer.MAX_IDENTITY_XML_BYTE_SIZE);
		addFile(2, 1);
		addFile(3, XMLTransformer.MAX_IDENTITY_XML_BYTE_SIZE - 1);
		assertEditions(mQueue.poll(5), 0);
		assertEditions(mQueue.poll(5), 1);
		assertEditions(mQueue.poll(5), 2, 3);
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return null;
	}

}
