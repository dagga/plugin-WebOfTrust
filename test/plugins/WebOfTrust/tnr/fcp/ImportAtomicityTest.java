/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.fcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.SubscriptionManager;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.network.input.EditionHint;
import plugins.WebOfTrust.network.input.IdentityDownloaderController;
import plugins.WebOfTrust.network.input.IdentityDownloaderFast;
import plugins.WebOfTrust.tnr.CanonicalDump;
import plugins.WebOfTrust.tnr.Keys;
import freenet.clients.fcp.FCPPluginMessage;
import freenet.keys.FreenetURI;

/**
 * Non-regression test (TNR): The import of a trust list and the change of a trust are atomic for
 * clients. If they fail, no matter where, nothing of them stays: no trusts, Scores, identities,
 * notifications, commands to the downloaders or edition hints. While they are running, nobody sees
 * a part of them. */
public final class ImportAtomicityTest extends AbstractJUnit4BaseTest {

	/** For how long a thread is given the chance to see something which it must not see. */
	private static final long GRACE_MILLIS = 300;

	private static final long TIMEOUT_SECONDS = 60;

	/** The trust list which H publishes first. */
	private static final List<String> OLD_TRUSTS = List.of("S=100", "K=40", "R=30");

	/** Distrusts S and thereby removes the Scores of its trustees, changes K, removes R, and
	 *  creates N1 and N2. */
	private static final List<String> NEW_TRUSTS = List.of("N1=70", "S=-100", "K=80", "N2=0");

	private WebOfTrust mWoT;

	private NamedNetwork n;

	private DownloaderHook mHook;

	private EventRecorder mClient;

	private final ExecutorService mThreads = Executors.newCachedThreadPool();

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		n = create(mWoT);
		mHook = new DownloaderHook(mWoT);
		mClient = new EventRecorder(n);
	}

	@After public void tearDown() throws Exception {
		mThreads.shutdownNow();
		assertTrue(mThreads.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS));
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private static NamedNetwork create(WebOfTrust wot) throws Exception {
		NamedNetwork result = new NamedNetwork(wot);
		result.createOwn("O", Keys.INSERT_O);
		result.createOwn("A", Keys.INSERT_A);
		result.add(List.of("H", "S", "K", "R", "S1", "S2"));
		result.declare("N1", "N2");
		result.setTrust("O", "H", 100);
		result.setTrust("A", "H", 50);
		result.publish("H", 1, OLD_TRUSTS);
		result.publish("S", 1, "S1=100", "S2=-20", "K=10");
		return result;
	}

	/** @return Everything which an import changes, except the identity H itself. */
	private static String dump(NamedNetwork network) throws Exception {
		String h = network.id("H");
		StringBuilder result = new StringBuilder();
		for(String line : dumpEverything(network).split("\n")) {
			if(!line.startsWith(h + " type="))
				result.append(line).append('\n');
		}
		return result.toString();
	}

	/** @return Everything which an import changes. */
	static String dumpEverything(NamedNetwork network) throws Exception {
		WebOfTrust wot = network.mWoT;
		StringBuilder result = new StringBuilder();
		synchronized(wot) {
			result.append(new CanonicalDump().dump(wot));
			IdentityDownloaderController controller = wot.getIdentityDownloaderController();
			synchronized(controller) {
				List<String> lines = new ArrayList<String>();
				for(EditionHint hint : controller.getIdentityDownloaderSlow().getQueue())
					lines.add("hint " + hint.getID() + " edition " + hint.getEdition());
				Method commands
					= IdentityDownloaderFast.class.getDeclaredMethod("getAllQueuedCommands");
				commands.setAccessible(true);
				for(Object command : (Iterable<?>)commands.invoke(
						controller.getIdentityDownloaderFast())) {
					lines.add(command.getClass().getSimpleName() + " "
						+ ((Persistent)command).getID());
				}
				Collections.sort(lines);
				for(String line : lines)
					result.append(line).append('\n');
			}
		}
		return result.toString();
	}

	private String dump() throws Exception {
		return dump(n);
	}

	private String dumpH() throws Exception {
		return new CanonicalDump().dumpIdentity(n.get("H"));
	}

	private int pendingNotifications() {
		return mWoT.getSubscriptionManager().getPendingNotificationAmount();
	}

	/** Lets the import fail at each of its calls to a downloader, the first one being in the middle
	 *  and the last one after everything was stored. */
	@Test public void testImportWhichFailsAnywhere() throws Exception {
		String before = dump();
		String beforeH = dumpH();
		long edition = 1;
		int failures = 0;

		for(;;) {
			AtomicInteger calls = new AtomicInteger();
			int failAt = failures + 1;
			mHook.set(function -> {
				if(calls.incrementAndGet() == failAt)
					throw new RuntimeException("Test: Failure at call " + failAt);
			});
			n.publish("H", ++edition, NEW_TRUSTS);
			mHook.set(null);
			if(calls.get() < failAt)
				break; // It did not fail anymore.

			++failures;
			String message = "Failure at call " + failAt;
			assertEquals(message, before, dump());
			// Only the edition is marked as not parseable.
			assertEquals(message, beforeH.replace("rawEdition=1 ", "rawEdition=" + edition + " ")
				.replace("fetchState=Fetched", "fetchState=ParsingFailed")
				.replace("latestEditionHint=1 ", "latestEditionHint=" + edition + " ")
				.replace("/WebOfTrust/1", "/WebOfTrust/" + edition), dumpH());
			assertEquals(message, 0, pendingNotifications());
			assertTrue(mWoT.verifyAndCorrectStoredScores());
		}
		assertTrue("" + failures, failures >= 5);

		// The same import without failures before has the same result.
		assertNotEquals(before, dump());
		WebOfTrust reference = constructEmptyWebOfTrust();
		try {
			NamedNetwork network = create(reference);
			EventRecorder client = new EventRecorder(network);
			network.publish("H", edition, NEW_TRUSTS);
			assertEquals(dump(network), dump());
			List<String> expected = client.takeEvents();
			List<String> events = mClient.takeEvents();
			// The old state in the event of H differs, it is ParsingFailed here.
			expected.remove(expected.size() - 1);
			assertTrue(events.remove(events.size() - 1).startsWith("Identity H: "));
			Collections.sort(expected);
			Collections.sort(events);
			assertEquals(expected, events);
		} finally {
			reference.terminate();
		}
	}

	/** The same for a trust list whose last entry is invalid. */
	@Test public void testImportWithInvalidLastTrust() throws Exception {
		String before = dump();
		List<String> trusts = new ArrayList<String>(NEW_TRUSTS);
		trusts.add("R=101");
		n.publish("H", 2, trusts);
		assertEquals(before, dump());
		assertEquals(0, pendingNotifications());
	}

	/** SetTrust and RemoveTrust: The client gets an error, and nothing has changed. */
	@Test public void testChangeOfTrustWhichFails() throws Exception {
		String before = dump();
		String beforeH = dumpH();
		for(String[] message : new String[][] {
				{ "Message", "SetTrust", "Truster", n.id("O"), "Trustee", n.id("H"),
					"Value", "-100", "Comment", "" },
				{ "Message", "RemoveTrust", "Truster", n.id("O"), "Trustee", n.id("S") },
				{ "Message", "RemoveTrust", "Truster", n.id("O"), "Trustee", n.id("H") } }) {
			// O does not trust S, so there is nothing which could fail.
			boolean fails = !message[5].equals(n.id("S"));
			mHook.set(function -> {
				throw new RuntimeException("Test: Failure");
			});
			FCPPluginMessage reply = mWoT.getFCPInterface().handlePluginFCPMessage(null,
				FCPPluginMessage.construct(FcpHarness.sfs(message), null));
			mHook.set(null);
			assertEquals(fails, reply.params.get("Message").equals("Error"));
			assertEquals(before, dump());
			assertEquals(beforeH, dumpH());
			assertEquals(0, pendingNotifications());
		}
	}

	private interface Operation {
		void run() throws Exception;
	}

	/** Deleting and restoring an own identity, each failing at each of its calls to a downloader.
	 *  Not creating one: If that fails before beginTrustListImport(), then abortTrustListImport()
	 *  fails due to an assert() instead of rolling back. */
	@Test public void testDeletionAndRestoringWhichFail() throws Exception {
		n.setTrust("A", "O", 100);
		n.setTrust("O", "A", 30);
		mClient.takeEvents();
		checkFailures(() -> mWoT.deleteOwnIdentity(n.id("A")));
		checkFailures(() -> mWoT.restoreOwnIdentity(new FreenetURI(Keys.INSERT_A)));
	}

	private void checkFailures(Operation operation) throws Exception {
		String before = dump();
		for(int failures = 0; ; ++failures) {
			AtomicInteger calls = new AtomicInteger();
			int failAt = failures + 1;
			mHook.set(function -> {
				if(calls.incrementAndGet() == failAt)
					throw new IllegalStateException("Test: Failure at call " + failAt);
			});
			try {
				operation.run();
				assertTrue(calls.get() < failAt);
				assertTrue(failures > 0);
				break;
			} catch(IllegalStateException e) {
				assertEquals("Test: Failure at call " + failAt, e.getMessage());
			} finally {
				mHook.set(null);
			}
			assertEquals("Failure at call " + failAt, before, dump());
			assertEquals(0, pendingNotifications());
		}
		assertNotEquals(before, dump());
		assertTrue(mClient.takeEvents().size() > 1);
	}

	/** The replies to all messages which read what an import changes.
	 *  Without the VersionIDs, which differ in each reply, and without the edition of H and its
	 *  state, as a failed import changes them as well. */
	private List<String> readAll() {
		List<String> result = new ArrayList<String>();
		for(String[] message : new String[][] {
				{ "Message", "GetTrusts" },
				{ "Message", "GetScores" },
				{ "Message", "GetIdentities" },
				{ "Message", "GetTrustees", "Identity", n.id("H"), "Context", "" },
				{ "Message", "GetTrusteesCount", "Identity", n.id("H") },
				{ "Message", "GetTrusters", "Identity", n.id("S"), "Context", "" },
				{ "Message", "GetIdentitiesByScore", "Selection", "+", "Context", "",
					"WantTrustValues", "true" },
				{ "Message", "GetIdentity", "Identity", n.id("S"), "Truster", n.id("O") },
				{ "Message", "GetTrust", "Truster", n.id("H"), "Trustee", n.id("K") },
				{ "Message", "GetScore", "Truster", n.id("O"), "Trustee", n.id("K") } }) {
			StringBuilder reply = new StringBuilder();
			for(String line : n.request(message).toOrderedString().split("\n")) {
				if(!line.contains("VersionID") && !line.contains("CurrentEditionFetchState"))
					reply.append(line.replaceAll("/WebOfTrust/[0-9]+$", "")).append('\n');
			}
			result.add(reply.toString());
		}
		return result;
	}

	/** While an import has stored everything but not committed it, other threads see nothing of it,
	 *  or they wait for its end. Each reply is either completely old or completely new. */
	@Test public void testReadingDuringImport() throws Exception {
		checkReadingDuringImport(false);
	}

	/** The same if the import fails afterwards: All replies are the old ones. */
	@Test public void testReadingDuringImportWhichFails() throws Exception {
		checkReadingDuringImport(true);
	}

	private void checkReadingDuringImport(boolean fail) throws Exception {
		List<String> before = readAll();
		CountDownLatch everythingStored = new CountDownLatch(1);
		CountDownLatch mayContinue = new CountDownLatch(1);
		mHook.set(function -> {
			if(!function.equals("onNewEditionImported"))
				return;
			// It is called again after a failure
			mHook.set(null);
			everythingStored.countDown();
			try {
				assertTrue(mayContinue.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
			} catch(InterruptedException e) {
				throw new RuntimeException(e);
			}
			if(fail)
				throw new RuntimeException("Test: Failure");
		});
		Future<?> importer = mThreads.submit(() -> n.publish("H", 2, NEW_TRUSTS));
		assertTrue(everythingStored.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

		SubscriptionManager manager = mWoT.getSubscriptionManager();
		Future<List<String>> reader = mThreads.submit(this::readAll);
		Future<?> notifier = mThreads.submit(manager);
		// Whether they have to wait for the import is not specified: With db4o they do.
		boolean readDuringImport = finishes(reader);
		finishes(notifier);
		assertEquals("Received before the commit", 0, mClient.takeReceived().size());
		assertFalse(importer.isDone());
		if(readDuringImport)
			assertEquals(before, reader.get());

		mayContinue.countDown();
		importer.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
		notifier.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
		List<String> after = readAll();
		List<String> read = reader.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
		boolean isNew = false;
		for(int i = 0; i < before.size(); ++i) {
			if(fail) {
				assertEquals(before.get(i), after.get(i));
			} else {
				assertNotEquals(before.get(i), after.get(i));
				isNew |= read.get(i).equals(after.get(i));
			}
			// Once a reply was new, the following ones are.
			assertEquals(isNew ? after.get(i) : before.get(i), read.get(i));
		}

		manager.run();
		int received = mClient.takeReceived().size();
		if(fail)
			assertEquals(0, received);
		else
			assertTrue("" + received, received > NEW_TRUSTS.size());
	}

	private static boolean finishes(Future<?> future) throws Exception {
		try {
			future.get(GRACE_MILLIS, TimeUnit.MILLISECONDS);
			return true;
		} catch(TimeoutException e) {
			return false;
		}
	}

}
