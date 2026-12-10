/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static org.junit.Assert.*;

import java.io.File;
import java.net.MalformedURLException;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.IdentityFileQueue;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.exceptions.InvalidParameterException;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.network.input.IdentityDownloaderFast.IdentityDownloaderFastStatistics;
import freenet.client.ClientMetadata;
import freenet.client.FetchResult;
import freenet.keys.USK;
import freenet.support.io.ArrayBucket;

/**
 * Tests {@link IdentityDownloaderFast} without a Freenet node, i.e. with
 * {@link WebOfTrust#getPluginRespirator()} == null. */
public final class IdentityDownloaderFastTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWebOfTrust;

	private IdentityDownloaderFast mDownloader;

	/** ID of an {@link OwnIdentity}. */
	private String mOwn;

	/** ID of an {@link Identity} trusted with 100 by {@link #mOwn}. */
	private String mTrusted;

	/** ID of an {@link Identity} trusted with 0 by {@link #mOwn}, e.g. due to having solved an
	 *  introduction puzzle. */
	private String mZeroTrusted;

	/** ID of an {@link Identity} distrusted by {@link #mOwn}. */
	private String mDistrusted;

	/** ID of an {@link Identity} not trusted by anyone. */
	private String mUnknown;


	@Before public void setUp() throws MalformedURLException, InvalidParameterException,
			UnknownIdentityException {

		mWebOfTrust = constructEmptyWebOfTrust();
		mDownloader = mWebOfTrust.getIdentityDownloaderController().getIdentityDownloaderFast();

		mOwn = addRandomOwnIdentities(1).get(0).getID();
		mTrusted = addRandomIdentities(1).get(0).getID();
		mZeroTrusted = addRandomIdentities(1).get(0).getID();
		mDistrusted = addRandomIdentities(1).get(0).getID();
		mUnknown = addRandomIdentities(1).get(0).getID();

		mWebOfTrust.setTrust(mOwn, mTrusted, (byte)100, "");
		mWebOfTrust.setTrust(mOwn, mZeroTrusted, (byte)0, "");
		mWebOfTrust.setTrust(mOwn, mDistrusted, (byte)-1, "");
		
		// IdentityDownloaderSlow stores an EditionHint for each new OwnIdentity which fails
		// EditionHint.startupDatabaseIntegrityTest() ("Legacy getLatestEditionHint() too low"),
		// so testDatabaseIntegrityAfterTermination() would fail. This test is about
		// IdentityDownloaderFast, which doesn't use EditionHints, so delete them.
		// TODO: Remove once IdentityDownloaderSlow / EditionHint are fixed.
		mWebOfTrust.getIdentityDownloaderController().getIdentityDownloaderSlow()
			.deleteAllCommands();
	}

	private IdentityDownloaderFastStatistics statistics() {
		return mDownloader.new IdentityDownloaderFastStatistics();
	}

	/** @param identityID We use the ID instead of the Identity object because the WebOfTrust may
	 *      have been restarted, which invalidates the objects. */
	private boolean getShouldFetchState(String identityID) throws UnknownIdentityException {
		synchronized(mWebOfTrust) {
		synchronized(mWebOfTrust.getIdentityDownloaderController()) {
		synchronized(Persistent.transactionLock(mWebOfTrust.getDatabase())) {
			return mDownloader.getShouldFetchState(mWebOfTrust.getIdentityByID(identityID));
		}}}
	}

	/** Asserts which Identitys the downloader wants to download as specified by its JavaDoc:
	 *  OwnIdentitys and Identitys with a Trust >= 0 from an OwnIdentity. */
	private void assertShouldFetchStates(boolean own, boolean trusted, boolean zeroTrusted,
			boolean distrusted, boolean unknown) throws UnknownIdentityException {

		assertEquals(own,         getShouldFetchState(mOwn));
		assertEquals(trusted,     getShouldFetchState(mTrusted));
		assertEquals(zeroTrusted, getShouldFetchState(mZeroTrusted));
		assertEquals(distrusted,  getShouldFetchState(mDistrusted));
		assertEquals(unknown,     getShouldFetchState(mUnknown));
	}

	/** Without a Freenet node the {@link IdentityDownloaderFast.DownloadScheduler} is never run
	 *  automatically, so the callbacks' {@link IdentityDownloaderFast.StartDownloadCommand}s stay
	 *  queued. */
	@Test public void testCallbacksQueueCommands() throws UnknownIdentityException,
			InvalidParameterException {

		assertShouldFetchStates(true, true, true, false, false);
		IdentityDownloaderFastStatistics s = statistics();
		assertEquals(3, s.mScheduledForStartingDownloads);
		assertEquals(0, s.mScheduledForStoppingDownloads);
		assertEquals(0, s.mRunningDownloads);
		assertEquals(0, s.mDownloadedEditions);
		assertEquals(0, s.mDownloadProcessingFailures);

		// Removing the Trust deletes the queued command.
		mWebOfTrust.removeTrust(mOwn, mTrusted);
		assertShouldFetchStates(true, false, true, false, false);
		// Distrusting deletes the queued command.
		mWebOfTrust.setTrust(mOwn, mZeroTrusted, (byte)-1, "");
		assertShouldFetchStates(true, false, false, false, false);
		// Trusting queues a command.
		mWebOfTrust.setTrust(mOwn, mDistrusted, (byte)1, "");
		assertShouldFetchStates(true, false, false, true, false);

		s = statistics();
		assertEquals(2, s.mScheduledForStartingDownloads);
		assertEquals(0, s.mScheduledForStoppingDownloads);
		assertEquals(0, s.mRunningDownloads);
	}

	/** start() deletes the commands of the previous session and queues a command for each
	 *  Identity which should be downloaded. */
	@Test public void testStartAfterRestart() throws UnknownIdentityException {
		File database = mWebOfTrust.getDatabaseFile();
		mWebOfTrust.terminate();
		assertTrue(mWebOfTrust.isTerminated());

		mWebOfTrust = new WebOfTrust(database.toString());
		mDownloader = mWebOfTrust.getIdentityDownloaderController().getIdentityDownloaderFast();

		assertShouldFetchStates(true, true, true, false, false);
		IdentityDownloaderFastStatistics s = statistics();
		assertEquals(3, s.mScheduledForStartingDownloads);
		assertEquals(0, s.mScheduledForStoppingDownloads);
		assertEquals(0, s.mRunningDownloads);
	}

	@Test public void testStartTwice() {
		try {
			mDownloader.start();
			fail("start() must not be allowed twice");
		} catch(IllegalStateException e) {}
	}

	/**
	 * fred may call {@link IdentityDownloaderFast#onFound(USK, long, FetchResult)} after
	 * {@link IdentityDownloaderFast#terminate()}: Cancelling a USK subscription does not cancel
	 * the download of an edition which it had already found.
	 * Pins the current behavior: The edition is passed to the {@link IdentityFileQueue}. */
	@Test public void testOnFoundAfterTerminate() throws MalformedURLException,
			UnknownIdentityException {
		
		IdentityFileQueue queue = mWebOfTrust.getIdentityFileQueue();
		USK usk = USK.create(mWebOfTrust.getIdentityByID(mTrusted).getRequestURI());

		mWebOfTrust.terminate();
		assertTrue(mWebOfTrust.isTerminated());
		int queued = queue.getStatistics().mTotalQueuedFiles;

		mDownloader.onFound(usk, 1, new FetchResult(new ClientMetadata(),
			new ArrayBucket("<WoT/>".getBytes())));
		assertEquals(queued + 1, queue.getStatistics().mTotalQueuedFiles);

		// Already terminated, prevent testDatabaseIntegrityAfterTermination() from failing.
		mWebOfTrust = null;
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWebOfTrust;
	}
}
