/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;

import org.junit.Before;
import org.junit.Test;

import freenet.client.ClientMetadata;
import freenet.client.FetchResult;
import freenet.keys.FreenetURI;
import freenet.keys.USK;
import freenet.support.io.ArrayBucket;
import plugins.WebOfTrust.tnr.Keys;

/**
 * GitHub issue #10: The legacy {@link IdentityFetcher}, which can still be enabled by
 * IdentityDownloaderController.USE_LEGACY_REFERENCE_IMPLEMENTATION, frees the Bucket of the
 * FetchResult which {@link IdentityFetcher#onFound(USK, long, FetchResult)} receives, also if
 * reading it fails. Runs without a Freenet node, so no USK subscription is started. */
public final class IdentityFetcherOnFoundTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	private IdentityFetcher mFetcher;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Before public void setUp() {
		mWoT = constructEmptyWebOfTrust();
		mFetcher = new IdentityFetcher(mWoT, null, mWoT.getIdentityFileQueue(),
			mWoT.getIdentityDownloaderController());
	}

	@SuppressWarnings("serial")
	private static class FreeRecordingBucket extends ArrayBucket {
		boolean mFreed = false;

		FreeRecordingBucket() {
			super("<WoT/>".getBytes());
		}

		@Override public void free() {
			mFreed = true;
			super.free();
		}
	}

	@Test public void testBucketIsFreed() throws Exception {
		IdentityFileQueue queue = mWoT.getIdentityFileQueue();
		int queued = queue.getStatistics().mTotalQueuedFiles;
		USK usk = USK.create(new FreenetURI(Keys.REQUEST_A));

		FreeRecordingBucket data = new FreeRecordingBucket();
		mFetcher.onFound(usk, 1, new FetchResult(new ClientMetadata(), data));
		assertTrue(data.mFreed);
		assertEquals(queued + 1, queue.getStatistics().mTotalQueuedFiles);

		@SuppressWarnings("serial")
		FreeRecordingBucket unreadable = new FreeRecordingBucket() {
			@Override public InputStream getInputStream() throws IOException {
				throw new IOException("Test");
			}
		};
		mFetcher.onFound(usk, 2, new FetchResult(new ClientMetadata(), unreadable));
		assertTrue(unreadable.mFreed);
		assertEquals(queued + 1, queue.getStatistics().mTotalQueuedFiles);
	}
}
