/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import freenet.clients.fcp.FCPPluginConnection;
import freenet.clients.fcp.FCPPluginMessage;
import freenet.clients.http.SimpleToadletServer;
import freenet.clients.http.Toadlet;
import freenet.node.RequestClient;
import freenet.support.CurrentTimeUTC;
import plugins.WebOfTrust.SubscriptionManagerFCPTest.ReplyReceiver;
import plugins.WebOfTrust.network.input.IdentityDownloaderController;
import plugins.WebOfTrust.network.input.IdentityDownloaderRandom;
import plugins.WebOfTrust.network.input.IdentityDownloaderSlow;
import plugins.WebOfTrust.ui.fcp.FCPClientReferenceImplementation;
import plugins.WebOfTrust.ui.web.WebInterface;
import plugins.WebOfTrust.ui.web.WebInterfaceToadlet;

/**
 * Tests that nothing of the node refers to WoT anymore after it was unloaded.
 *
 * FCP clients rely on that: fred only tells a client that its connection is closed, by an
 * {@link IOException}, once the {@link WebOfTrust} object was garbage collected. Until then it
 * passes the messages to the unloaded WoT, even if a new one was loaded meanwhile, which fails as
 * the database and the JAR are closed. */
public final class UnloadTest extends AbstractDatabaseFileNodeTest {

	/** What we wait for typically happens within seconds, the rest is for slow machines. */
	private static final long TIMEOUT_MILLIS = SECONDS.toMillis(60);

	/**
	 * WoT only creates its {@link WebInterface} if the one of the node is enabled, which it isn't
	 * in test nodes. Pretend that it is instead of enabling it: It would open a port, whose number
	 * cannot be configured in test nodes. */
	private void enableWebInterface() throws Exception {
		SimpleToadletServer container = getNode().clientCore.getToadletContainer();
		Field thread = SimpleToadletServer.class.getDeclaredField("myThread");
		thread.setAccessible(true);
		thread.set(container, new Thread("Is never started"));
		assertTrue(getNode().config.get("fproxy").getBoolean("enabled"));
		// WoT puts its menu after the first one of the node.
		container.getPageMaker().addNavigationCategory("/", "Node", "Node", null);
		
		// Otherwise findToadlet() redirects everything to the wizard for new users.
		getNode().config.get("fproxy").set("hasCompletedWizard", true);
	}

	private Toadlet findToadlet(String path) throws Exception {
		return getNode().clientCore.getToadletContainer().findToadlet(new URI(path));
	}

	/**
	 * If the homepage stays then opening it after WoT was unloaded makes a thread of the node use
	 * 100% CPU forever: Without a login it redirects to the page for logging in. As that isn't
	 * available anymore, fred uses the homepage for its URI as well, which redirects again. */
	@Test public void testWebInterfaceIsRemoved() throws Exception {
		String[] pages = { "/", "/LogIn", "/MyIdentity", "/KnownIdentities", "/Statistics",
			"/LogOut", "/CreateOwnIdentity", "/ShowIdentity", "/GetPuzzle", "/GetIdenticon" };
		
		enableWebInterface();
		loadWoT();
		for(String page : pages) {
			assertTrue(page,
				findToadlet(WebOfTrust.SELF_URI + page) instanceof WebInterfaceToadlet);
		}
		
		unloadWoT();
		for(String page : pages) {
			assertFalse(page,
				findToadlet(WebOfTrust.SELF_URI + page) instanceof WebInterfaceToadlet);
		}
	}

	/** Is a separate function so no local variable of the test refers to the WoT. */
	private WeakReference<WebOfTrust> loadAndUseWoT() throws Exception {
		WebOfTrust wot = loadWoT();
		// Starts downloads of the seed identities, which never finish as the node has no peers.
		wot.createOwnIdentity("test", true, null);
		IdentityDownloaderSlow downloader
			= wot.getIdentityDownloaderController().getIdentityDownloaderSlow();
		long deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;
		while(downloader.new IdentityDownloaderSlowStatistics().mRunningDownloads == 0) {
			assertTrue("No downloads were started", System.currentTimeMillis() < deadline);
			Thread.sleep(100);
		}
		startRandomDownload(wot);
		return new WeakReference<>(wot);
	}

	/** Makes the {@link IdentityDownloaderRandom} subscribe to an Identity which is only trusted by
	 *  a seed identity. */
	private void startRandomDownload(WebOfTrust wot) throws Exception {
		IdentityDownloaderRandom downloader
			= wot.getIdentityDownloaderController().getIdentityDownloaderRandom();
		synchronized(wot) {
		synchronized(wot.getIntroductionPuzzleStore()) {
		synchronized(wot.getIdentityDownloaderController()) {
		synchronized(wot.getSubscriptionManager()) {
			Identity seed = wot.getAllNonOwnIdentities().iterator().next();
			Identity indirect = wot.addIdentity(getRandomRequestURI().toString());
			synchronized(Persistent.transactionLock(wot.getDatabase())) {
				wot.beginTrustListImport();
				wot.setTrustWithoutCommit(seed, indirect, (byte)100, "");
				wot.finishTrustListImport();
				indirect.onFetched(1, true, CurrentTimeUTC.get());
				indirect.storeAndCommit();
			}
		}}}}
		Method startRound
			= IdentityDownloaderRandom.class.getDeclaredMethod("startRoundForUnitTests");
		startRound.setAccessible(true);
		startRound.invoke(downloader);
	}

	@Test public void testUnloadedWoTIsGarbageCollected() throws Exception {
		enableWebInterface();
		WeakReference<WebOfTrust> wot = loadAndUseWoT();
		
		// Like a client plugin which keeps its connection.
		FCPPluginConnection connection = getNode().clientCore.getFCPServer()
			.createFCPPluginConnectionForIntraNodeFCP(
				FCPClientReferenceImplementation.WOT_FCP_NAME, new ReplyReceiver());
		for(String type : new String[] { "Identities", "Trusts", "Scores" }) {
			FCPPluginMessage subscribe = FCPPluginMessage.construct();
			subscribe.params.putSingle("Message", "Subscribe");
			subscribe.params.putSingle("To", type);
			FCPPluginMessage reply = connection.sendSynchronous(subscribe, SECONDS.toNanos(60));
			assertTrue(reply.errorMessage, reply.success);
		}
		
		// fred keeps those of some requests for long after they have finished, for example in
		// freenet.client.async.ClientRequestSelector.recentSuccesses.
		RequestClient[] requestClients = {
			getWebOfTrust().getRequestClient(),
			getWebOfTrust().getIntroductionServer().getRequestClient(),
		};
		
		// It also keeps the requests themselves for up to 10 minutes after they were cancelled, for
		// example in the timeout job of freenet.node.RequestSender.
		IdentityDownloaderController downloaders = getWebOfTrust().getIdentityDownloaderController();
		List<Object> requests = new ArrayList<>();
		for(Object downloader : new Object[] {
				downloaders.getIdentityDownloaderFast(), downloaders.getIdentityDownloaderSlow(),
				downloaders.getIdentityDownloaderRandom() }) {
			Field downloads = downloader.getClass().getDeclaredField("mDownloads");
			downloads.setAccessible(true);
			int count = requests.size();
			synchronized(getWebOfTrust()) {
				requests.addAll(((Map<?, ?>)downloads.get(downloader)).values());
			}
			assertTrue(downloader.getClass().toString(), requests.size() > count);
		}
		downloaders = null;
		
		assertNotNull(wot.get());
		unloadWoT();
		
		long deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;
		while(wot.get() != null && System.currentTimeMillis() < deadline) {
			System.gc();
			Thread.sleep(100);
		}
		assertNull("Something still refers to the unloaded WoT", wot.get());
		Reference.reachabilityFence(requestClients);
		Reference.reachabilityFence(requests);
		
		assertThrows(IOException.class, () -> connection.send(FCPPluginMessage.construct()));
	}

}
