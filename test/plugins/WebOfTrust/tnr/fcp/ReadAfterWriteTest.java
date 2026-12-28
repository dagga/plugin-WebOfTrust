/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.fcp;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.SubscriptionManager;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.tnr.Keys;
import freenet.clients.fcp.FCPPluginMessage;
import freenet.support.SimpleFieldSet;

/**
 * Non-regression test (TNR) of what clients rely on if they read while the database changes:
 * - After the reply to a message which changes something, each following message sees the change,
 *   also if another thread sends it.
 * - When a client receives an event notification, it can already read what was announced.
 * - Nobody sees new trusts with old Scores, nor only some of the changes of an import.
 *
 * For the concurrent tests, H publishes a trust list whose content is determined by its version:
 * Each trust has the value {@link #trustValue(int)}, and the trustee X is only in the even ones.
 * So each reply tells which version it shows. */
public final class ReadAfterWriteTest extends AbstractJUnit4BaseTest {

	private static final int VERSIONS = 40;

	/** How often all versions are imported. */
	private static final int ROUNDS = 5;

	private static final List<String> TRUSTEES = NamedNetwork.numbered("T", 8);

	private static final long TIMEOUT_SECONDS = 120;

	private WebOfTrust mWoT;

	private NamedNetwork n;

	private final ExecutorService mThreads = Executors.newCachedThreadPool();

	private volatile boolean mWriterFinished;

	private long mEdition = 0;

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		n = new NamedNetwork(mWoT);
		n.createOwn("O", Keys.INSERT_O);
		n.add(List.of("H", "X", "D"));
		n.add(TRUSTEES);
		n.setTrust("O", "H", 100);
	}

	@After public void tearDown() throws Exception {
		mThreads.shutdownNow();
		assertTrue(mThreads.awaitTermination(TIMEOUT_SECONDS, SECONDS));
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	// Without concurrency

	/** Executes the code in another thread, like another client. */
	private void elsewhere(Callable<Void> code) throws Exception {
		mThreads.submit(code).get(TIMEOUT_SECONDS, SECONDS);
	}

	@Test public void testEachChangeIsVisibleAfterItsReply() throws Exception {
		n.request("Message", "SetTrust", "Truster", n.id("O"), "Trustee", n.id("D"),
			"Value", "33", "Comment", "");
		elsewhere(() -> {
			assertEquals(33, (int)n.getTrust("O", "D"));
			assertEquals(33, (int)n.getScore("O", "D"));
			assertTrue(n.getTrustees("O").contains("D"));
			assertEquals(List.of("O"), n.getTrusters("D"));
			assertTrue(n.getTrusts().contains("O>D"));
			assertTrue(n.getScores().contains("O>D"));
			assertTrue(n.getIdentitiesByScore("O", "+").contains("O>D"));
			return null;
		});

		n.request("Message", "SetTrust", "Truster", n.id("O"), "Trustee", n.id("D"),
			"Value", "-1", "Comment", "");
		elsewhere(() -> {
			assertEquals(-1, (int)n.getTrust("O", "D"));
			assertEquals(-1, (int)n.getScore("O", "D"));
			assertEquals(List.of("O>D"), n.getIdentitiesByScore("O", "-"));
			return null;
		});

		n.request("Message", "RemoveTrust", "Truster", n.id("O"), "Trustee", n.id("D"));
		elsewhere(() -> {
			assertNull(n.getTrust("O", "D"));
			assertNull(n.getScore("O", "D"));
			assertEquals(List.of(), n.getTrusters("D"));
			assertFalse(n.getScores().contains("O>D"));
			return null;
		});

		n.request("Message", "CreateIdentity", "Nickname", "Alice", "PublishTrustList", "true",
			"PublishIntroductionPuzzles", "false", "Context", "Test",
			"InsertURI", Keys.INSERT_A);
		n.declareKey("A", Keys.REQUEST_A);
		elsewhere(() -> {
			assertEquals(Set.of("O", "A"), new HashSet<String>(n.getOwnIdentities()));
			assertTrue(n.getIdentities().contains("A"));
			assertEquals(List.of("A"), n.getIdentities("Test"));
			assertEquals(Integer.MAX_VALUE, (int)n.getScore("A", "A"));
			return null;
		});

		n.request("Message", "AddContext", "Identity", n.id("O"), "Context", "Test");
		n.request("Message", "RemoveContext", "Identity", n.id("A"), "Context", "Test");
		n.request("Message", "SetProperty", "Identity", n.id("O"), "Property", "P",
			"Value", "1");
		elsewhere(() -> {
			assertEquals(List.of("O"), n.getIdentities("Test"));
			assertEquals("1", n.request("Message", "GetProperty", "Identity", n.id("O"),
				"Property", "P").get("Property"));
			return null;
		});

		n.declareKey("S", Keys.REQUEST_S);
		n.request("Message", "AddIdentity", "RequestURI", Keys.REQUEST_S);
		elsewhere(() -> {
			assertTrue(n.getIdentities().contains("S"));
			return null;
		});
	}

	// With concurrency

	/** From -100 to 95, so H distrusts all trustees in the first half of the versions. */
	private static int trustValue(int version) {
		return version * 5 - 100;
	}

	private void importVersion(int version) {
		List<String> trusts = NamedNetwork.trusts(TRUSTEES, trustValue(version));
		if(version % 2 == 0)
			trusts.add(version % 5, "X=" + trustValue(version));
		n.publish("H", ++mEdition, trusts);
	}

	/** Imports all versions. Before each one, O gives the trust value of it to D. */
	private Void write() throws Exception {
		try {
			for(int version = 1; version < VERSIONS; ++version) {
				n.setTrust("O", "D", trustValue(version));
				importVersion(version);
			}
			return null;
		} finally {
			mWriterFinished = true;
		}
	}

	/** Runs the given readers during {@link #write()}, repeatedly. */
	private void readWhileWriting(List<Callable<Void>> readers) throws Exception {
		for(int round = 0; round < ROUNDS; ++round) {
			n.setTrust("O", "D", trustValue(0));
			importVersion(0);
			mWoT.getSubscriptionManager().run();
			mWriterFinished = false;
			List<Future<Void>> threads = new ArrayList<Future<Void>>();
			for(Callable<Void> reader : readers)
				threads.add(mThreads.submit(reader));
			threads.add(mThreads.submit(this::write));
			for(Future<Void> thread : threads)
				thread.get(TIMEOUT_SECONDS, SECONDS);
		}
	}

	/** @param type "Trusts" or "Scores"
	 *  @param truster The truster of the entries to look at
	 *  @return The version of H's trust list. All entries must be of the same one. */
	private int readVersion(String type, String truster) {
		SimpleFieldSet reply = n.request("Message", "Get" + type);
		Set<Integer> values = new HashSet<Integer>();
		Set<String> trustees = new HashSet<String>();
		int amount = reply.getInt(type + ".Amount", -1);
		for(int i = 0; i < amount; ++i) {
			String trustee = n.name(reply.get(type + "." + i + ".Trustee"));
			if(n.name(reply.get(type + "." + i + ".Truster")).equals(truster)
					&& (trustee.equals("X") || TRUSTEES.contains(trustee))) {
				trustees.add(trustee);
				values.add(reply.getInt(type + "." + i + ".Value", Integer.MIN_VALUE));
			}
		}
		assertEquals(type + " of different versions: " + values, 1, values.size());
		int value = values.iterator().next();
		int version = type.equals("Trusts") ? versionOfTrust(value) : versionOfScore(value);
		assertTrue(trustees.containsAll(TRUSTEES));
		assertEquals(version % 2 == 0, trustees.contains("X"));
		return version;
	}

	private static int versionOfTrust(int value) {
		return (value + 100) / 5;
	}

	/** O gives a capacity of 40 percent to H. */
	private static int versionOfScore(int value) {
		return versionOfTrust(value * 100 / 40);
	}

	private Void readTrustsAndScores() {
		int version = 0;
		boolean finished;
		do {
			finished = mWriterFinished;
			int trusts = readVersion("Trusts", "H");
			assertTrue("Old trusts after new Scores: " + version + " " + trusts,
				trusts >= version);
			int scores = readVersion("Scores", "O");
			assertTrue("Old Scores after new trusts: " + trusts + " " + scores,
				scores >= trusts);
			version = scores;
		} while(!finished);
		assertEquals(VERSIONS - 1, version);
		return null;
	}

	/** A single reply contains the trust and the Score of D, which must fit. */
	private Void readTrustWithScore() {
		boolean finished;
		do {
			finished = mWriterFinished;
			SimpleFieldSet reply = n.request("Message", "GetIdentity", "Identity", n.id("D"),
				"Truster", n.id("O"));
			assertNotNull(reply.get("Trusts.0.Value"));
			assertEquals(reply.get("Trusts.0.Value"), reply.get("Scores.0.Value"));
		} while(!finished);
		return null;
	}

	@Test public void testTrustsAndScoresFitDuringImports() throws Exception {
		List<Callable<Void>> readers = new ArrayList<Callable<Void>>();
		readers.add(this::readTrustsAndScores);
		readers.add(this::readTrustsAndScores);
		readers.add(this::readTrustWithScore);
		readWhileWriting(readers);
	}

	/** Another client changes the trust of X, which H also trusts, and reads it after each reply. */
	private Void changeAndRead() {
		int value = 0;
		boolean finished;
		do {
			finished = mWriterFinished;
			value = value % 100 + 1; // Positive, for GetIdentitiesByScore
			n.request("Message", "SetTrust", "Truster", n.id("O"), "Trustee", n.id("X"),
				"Value", "" + value, "Comment", "");
			assertEquals(value, (int)n.getTrust("O", "X"));
			// The own trust overrides the one of H.
			assertEquals(value, (int)n.getScore("O", "X"));
			assertTrue(n.getIdentitiesByScore("O", "+").contains("O>X"));
			n.request("Message", "SetProperty", "Identity", n.id("O"), "Property", "P",
				"Value", "" + value);
			assertEquals("" + value, n.request("Message", "GetProperty", "Identity", n.id("O"),
				"Property", "P").get("Property"));
			n.request("Message", "RemoveTrust", "Truster", n.id("O"), "Trustee", n.id("X"));
			assertNull(n.getTrust("O", "X"));
		} while(!finished);
		return null;
	}

	@Test public void testOwnChangesAreVisibleDuringImports() throws Exception {
		readWhileWriting(List.of(this::changeAndRead));
	}

	@Test public void testNotificationsDoNotArriveBeforeTheData() throws Exception {
		CapturingFcpClient client = new CapturingFcpClient(FcpHarness.CONNECTION_ID);
		client.install(mWoT);
		SubscriptionManager manager = mWoT.getSubscriptionManager();
		manager.subscribeToTrusts(client.getID());
		manager.subscribeToScores(client.getID());

		readWhileWriting(List.of(() -> {
			boolean finished;
			do {
				finished = mWriterFinished;
				manager.run();
			} while(!finished);
			return null;
		}, () -> {
			client.takeReceived(); // Of the preparation of this round
			int trusts = 0;
			int scores = 0;
			while(trusts < VERSIONS - 1 || scores < VERSIONS - 1) {
				for(FCPPluginMessage message : client.takeReceived()) {
					String type = message.params.get("SubscriptionType");
					SimpleFieldSet after = message.params.subset("After");
					String truster = after.get(type + ".0.Truster");
					String trustee = after.get(type + ".0.Trustee");
					if(truster == null || n.name(trustee).equals("D"))
						continue; // The trust to X was removed.
					int value = NamedNetwork.value(after.get(type + ".0.Value"));
					if(type.equals("Trusts")) {
						trusts = versionOfTrust(value);
						assertTrue(readVersion("Trusts", "H") >= trusts);
						// The Scores were changed by the same transaction.
						assertTrue(readVersion("Scores", "O") >= trusts);
					} else {
						scores = versionOfScore(value);
						assertTrue(readVersion("Scores", "O") >= scores);
					}
				}
				assertFalse(Thread.currentThread().isInterrupted());
				Thread.yield();
			}
			return null;
		}));
	}

}
