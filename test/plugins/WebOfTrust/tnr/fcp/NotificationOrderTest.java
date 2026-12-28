/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.fcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static plugins.WebOfTrust.tnr.fcp.NamedNetwork.numbered;
import static plugins.WebOfTrust.tnr.fcp.NamedNetwork.trusts;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.SubscriptionManager;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.WebOfTrustInterface;
import plugins.WebOfTrust.tnr.GoldenFiles;
import plugins.WebOfTrust.tnr.Keys;
import freenet.keys.FreenetURI;

/**
 * Non-regression test (TNR) of the exact number and order of the event notifications which the
 * {@link SubscriptionManager} stores for a client, with the old and new values. The golden files
 * test/fixtures/fcp/NotificationOrder-*.txt contain one line for each notification, see
 * {@link EventRecorder}. In difference to {@link SubscriptionWireFormatTest} and
 * ScoreIncrementalEventsTest nothing is sorted or summarized.
 *
 * Which order is guaranteed:
 * - The trusts of a trust list are processed in the order of the list. Each one causes the
 *   notifications about a new trustee, about the trust, and about the changed Scores. The one
 *   about the trust is also stored if only its edition has changed, so there is one for each
 *   trust of an imported list.
 * - Then the trusts which are not in the list anymore are removed.
 * - The notification about the publisher itself is the last one.
 * - If many Scores are changed by a distrust or a removed trust, the order of their notifications
 *   is the one of a HashMap with the IDs as keys.
 * - Everything else is in the order of a database query which is not sorted. Which order that is
 *   depends on where the database stores the objects, but it is the same for all queries, see
 *   {@link ReplyOrderTest}. So where it matters, the tests ask WoT for this order first, and name
 *   the identities by it.
 *
 * To prove that the golden files don't depend on the database in another way, each scenario is
 * repeated with the identities being created in different orders. */
public final class NotificationOrderTest extends AbstractJUnit4BaseTest {

	private static final int CREATION_ORDERS = 6;

	private WebOfTrust mWoT;

	private NamedNetwork n;

	private EventRecorder mClient;

	/** Determines the order in which the identities are created. */
	private Random mCreationOrder;

	private final StringBuilder mTranscript = new StringBuilder();

	private interface Scenario {
		void run() throws Exception;
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	/** Runs the scenario with each creation order and compares its transcript with the golden
	 *  file. */
	private void check(String goldenFile, Scenario scenario) throws Exception {
		for(int seed = 0; seed < CREATION_ORDERS; ++seed) {
			start(seed);
			scenario.run();
			finish(goldenFile);
		}
	}

	private void start(int seed) {
		if(mWoT != null)
			mWoT.terminate();
		mWoT = constructEmptyWebOfTrust();
		n = new NamedNetwork(mWoT);
		mCreationOrder = new Random(seed);
		mTranscript.setLength(0);
	}

	private void finish(String goldenFile) {
		assertTrue(mWoT.verifyAndCorrectStoredScores());
		GoldenFiles.assertMatches("fcp/NotificationOrder-" + goldenFile + ".txt",
			mTranscript.toString());
	}

	/** Creates the own identities O, A and B, or only the first ones of them. */
	private void createOwn(int count) throws Exception {
		List<String> names = new ArrayList<String>(Arrays.asList("O", "A", "B").subList(0, count));
		Collections.shuffle(names, mCreationOrder);
		for(String name : names) {
			n.createOwn(name, name.equals("O") ? Keys.INSERT_O
				: name.equals("A") ? Keys.INSERT_A : Keys.INSERT_B);
		}
	}

	private void add(List<String> names) throws Exception {
		n.add(shuffled(names));
	}

	private List<String> shuffled(List<String> list) {
		List<String> result = new ArrayList<String>(list);
		Collections.shuffle(result, mCreationOrder);
		return result;
	}

	private void subscribe() throws Exception {
		mClient = new EventRecorder(n);
	}

	private void append(String title) {
		append(title, mClient.takeEvents());
	}

	private void append(String title, List<String> events) {
		mTranscript.append("# ").append(title).append(": ").append(events.size()).append('\n');
		for(String event : events)
			mTranscript.append(event).append('\n');
		mTranscript.append('\n');
	}

	/** New, changed, unchanged and removed trusts, in the order of the trust list. */
	@Test public void testTrustListImport() throws Exception {
		check("trust-list", () -> {
			createOwn(1);
			add(List.of("H", "K1", "K2", "X", "Y"));
			n.declare("T1", "T2", "T3", "T4", "T5");
			n.setTrust("O", "H", 100);
			subscribe();

			n.publish("H", 1, "T3=50:new", "K2=30:known", "T1=100", "T2=0", "T4=-20:bad",
				"K1=100");
			append("Edition 1: T1 to T4 are unknown identities, K1 and K2 known ones");
			n.publish("H", 2, "K1=100:only the comment is new", "T5=7", "T3=50:new", "T1=60",
				"K2=-30:known", "T4=10:better", "T2=0");
			append("Edition 2: another order, T5 is new, K2 is distrusted now, T4 not anymore");
			n.publish("H", 3, "K1=100:only the comment is new", "T5=7", "T3=50:new",
				"K2=-30:known", "T4=10:better", "T2=0");
			append("Edition 3: T1 is removed");
			n.publish("H", 4, "K1=100:only the comment is new", "T5=7", "T3=50:new",
				"K2=-30:known", "T4=10:better", "T2=0");
			append("Edition 4: no difference");
			n.publish("H", 3, "K1=1");
			append("Edition 3 again: obsolete");
			n.publish("H", 5, "K1=101");
			append("Edition 5: invalid trust value, not imported");
			n.publish("H", 6, "X=5", "K1=80", "T5=7", "T3=50:new", "K2=-30:known",
				"T4=10:better", "T2=0", "Y=-5");
			append("Edition 6: X and Y are new, K1 is changed");
		});
	}

	/** All trusts which are not in the new trust list are removed in one import, in the order of
	 *  GetTrustees. */
	@Test public void testManyRemovedTrusts() throws Exception {
		check("many-removed", () -> {
			createOwn(1);
			add(List.of("H"));
			n.setTrust("O", "H", 100);
			n.publish("H", 1, shuffled(addTrustees(30, "K1", "K2", "N")));
			nameTrustees("H", 30);
			subscribe();

			n.publish("H", 2, "K2=50", "N=-1", "K1=50");
			append("H keeps 2 of 32 trusts and distrusts N");
			assertEquals(4, n.getTrusts().size());
		});
	}

	/** An identity stops publishing its trust list and starts again. */
	@Test public void testTrustListNotPublishedAnymore() throws Exception {
		check("not-published", () -> {
			createOwn(1);
			add(List.of("H"));
			n.setTrust("O", "H", 100);
			n.publish("H", 1, shuffled(addTrustees(12)));
			nameTrustees("H", 12);
			subscribe();

			n.publishWithoutTrustList("H", 2);
			append("H does not publish its trust list anymore");
			assertEquals(List.of("O>H"), n.getTrusts());
			n.publishWithoutTrustList("H", 3);
			append("The next edition without trust list");
			n.publish("H", 4, trusts(numbered("T", 12), 50));
			append("H publishes the same trust list again");
		});
	}

	/** Adds the identities T1, T2, ... which will be renamed by {@link #nameTrustees}, and others.
	 *  @return A trust list with all of them. */
	private List<String> addTrustees(int count, String... others) throws Exception {
		List<String> names = numbered("T", count);
		names.addAll(Arrays.asList(others));
		add(names);
		return trusts(names, 50);
	}

	/** Renames T1, T2, ... in the order in which GetTrustees returns them. */
	private void nameTrustees(String truster, int count) {
		List<String> trustees = n.getTrustees(truster);
		trustees.removeIf(name -> !name.startsWith("T"));
		assertEquals(count, trustees.size());
		n.rename(trustees, "T");
	}

	/** H distrusts A, whose trustees lose their rank unless others trust them. */
	@Test public void testDistrustOfSubtree() throws Exception {
		check("distrust-of-subtree", () -> {
			createSubtree();
			n.publish("H", 1, "S=100", "U=100");
			subscribe();

			n.publish("H", 2, "S=-100", "U=100");
			append("H distrusts S. S1 stays trusted by U, S2 is distrusted by S.");
			n.publish("H", 3, "U=100");
			append("H removes its trust to S");
			n.removeTrust("O", "H");
			append("O removes its trust to H, so nobody but O has a rank");
		});
	}

	/** O trusts H, S trusts S1 to S5, S1 trusts S11, S11 trusts S111, S4 trusts S5,
	 *  S5 trusts S, U trusts S1. */
	private void createSubtree() throws Exception {
		createOwn(1);
		List<String> trusters = List.of("H", "S", "U", "S1", "S11", "S4", "S5");
		add(trusters);
		add(List.of("S2", "S3", "S111"));
		// The trust list of an identity is only imported if it has a Score.
		for(String truster : trusters)
			n.setTrust("O", truster, 1);
		n.publish("S", 1, "S1=100", "S2=-50", "S3=50", "S4=80", "S5=1");
		n.publish("U", 1, "S1=20");
		n.publish("S1", 1, "S11=100");
		n.publish("S11", 1, "S111=100");
		n.publish("S4", 1, "S5=60");
		n.publish("S5", 1, "S=10");
		n.setTrust("O", "H", 100);
		for(String truster : trusters) {
			if(!truster.equals("H"))
				n.removeTrust("O", truster);
		}
		assertEquals(List.of("O>H", "O>O"), sorted(n.getScores()));
	}

	private static List<String> sorted(List<String> list) {
		List<String> result = new ArrayList<String>(list);
		Collections.sort(result);
		return result;
	}

	/** A new trust raises the ranks of everything below the trustee: The Scores are updated
	 *  level by level, the trustees of an identity in the order of GetTrustees. */
	@Test public void testRaisedRanksOfSubtree() throws Exception {
		check("raised-ranks", () -> {
			createOwn(1);
			add(List.of("H", "P1", "P2", "S", "Z", "Z1", "T1", "T2", "T3", "T4"));
			n.setTrust("O", "H", 100);
			n.setTrust("O", "P1", 100);
			n.publish("P1", 1, "P2=100");
			n.publish("P2", 1, "S=100");
			n.publish("S", 1, trusts(shuffled(numbered("T", 4)), 100));
			nameTrustees("S", 4);
			for(String t : numbered("T", 4))
				n.publish(t, 1, "Z=100");
			n.publish("Z", 1, "Z1=100");
			subscribe();

			n.publish("H", 1, "S=100");
			append("The rank of S changes from 3 to 2");
			n.setTrust("O", "S", 90);
			append("The rank of S changes from 2 to 1");
		});
	}

	/** S trusts X and Y, X also trusts Y. If S gets a better rank, Y is computed twice if
	 *  GetTrustees returns it before X, so clients also get the notification about the
	 *  intermediate Score. */
	@Test public void testIntermediateScores() throws Exception {
		boolean twice = false;
		boolean once = false;
		// More creation orders than elsewhere to get both cases.
		for(int seed = 0; seed < 32 && !(twice && once); ++seed) {
			start(seed);
			createOwn(1);
			add(List.of("H", "S", "X", "Y"));
			n.setTrust("O", "H", 100);
			n.publish("H", 1, "S=100");
			n.publish("S", 1, shuffled(List.of("X=100", "Y=100")));
			n.publish("X", 1, "Y=100");
			subscribe();

			n.setTrust("O", "S", 100);
			append("The rank of S changes from 2 to 1");
			boolean yFirst = n.getTrustees("S").equals(List.of("Y", "X"));
			finish(yFirst ? "intermediate-score" : "no-intermediate-score");
			twice |= yFirst;
			once |= !yFirst;
		}
		assertTrue(twice && once);
	}

	/** New and better trusts change the Scores of all own identities, in the order of
	 *  GetOwnIdentities. */
	@Test public void testSeveralOwnIdentities() throws Exception {
		check("own-identities", () -> {
			createOwn(3);
			n.rename(n.getOwnIdentities(), "O");
			add(List.of("H", "K", "M"));
			n.declare("T1", "T2");
			for(String own : numbered("O", 3))
				n.setTrust(own, "H", 100);
			n.publish("H", 1, "K=10");
			subscribe();

			n.publish("H", 2, "T2=100", "K=60", "T1=-1", "M=0");
			append("H trusts K more, M, T1 and T2 are new");
		});
	}

	/** Same as {@link #testSeveralOwnIdentities()} for trusts which are lowered below 0 or
	 *  removed: The order is not the one of the own identities. */
	@Test public void testDistrustWithSeveralOwnIdentities() throws Exception {
		check("own-identities-distrust", () -> {
			createOwn(3);
			add(List.of("H", "K", "M", "K1", "K2"));
			for(String own : List.of("O", "A", "B"))
				n.setTrust(own, "H", 100);
			n.setTrust("A", "K", 75);
			n.publish("H", 1, "K=100", "M=100");
			n.publish("K", 1, "K1=100", "K2=100");
			subscribe();

			n.publish("H", 2, "K=-100", "M=100");
			append("H distrusts K, whom A trusts itself");
			n.publish("H", 3, "K=-100");
			append("H removes its trust to M");
			n.setTrust("A", "H", -1);
			append("A distrusts H");
		});
	}

	/** An own identity is created, deleted and restored. */
	@Test public void testOwnIdentityLifecycle() throws Exception {
		check("lifecycle", () -> {
			add(numbered("T", 5));
			subscribe();

			createOwn(1);
			append("O is created");
			for(String trustee : shuffled(numbered("T", 5)))
				n.setTrust("O", trustee, 50);
			mClient.takeEvents();

			append("O is deleted, the Scores are sorted here", deleteOwn("O"));

			// The trusts are not deleted, but clients are told that they are new.
			nameTrustees("O", 5);
			mWoT.restoreOwnIdentity(new FreenetURI(Keys.INSERT_O));
			append("O is restored");

			mWoT.restoreOwnIdentity(new FreenetURI(Keys.INSERT_A));
			n.declareKey("A", Keys.REQUEST_A);
			append("A is restored, which was not known");
		});
	}

	/**
	 * Deletes an own identity. The first notifications are about its given Scores, in the order of
	 * GetScores. The only exception is the Score which it gives to itself: It is replaced by a new
	 * object before, so its position is not specified.
	 *
	 * @return The notifications, with the ones about the Scores being sorted. */
	private List<String> deleteOwn(String name) throws Exception {
		String self = name + ">" + name;
		List<String> expected = n.getScores();
		expected.removeIf(score -> !score.startsWith(name + ">") || score.equals(self));
		mWoT.deleteOwnIdentity(n.id(name));

		List<String> events = mClient.takeEvents();
		List<String> scores = events.subList(0, expected.size() + 1);
		List<String> deleted = objects(scores);
		assertTrue(deleted.remove(self));
		assertEquals(expected, deleted);
		Collections.sort(scores);
		return events;
	}

	/** Deletion of an own identity which another one trusts: The other one keeps its Scores. */
	@Test public void testDeletionOfTrustedOwnIdentity() throws Exception {
		check("deletion", () -> {
			createOwn(2);
			add(List.of("T"));
			n.setTrust("A", "O", 100);
			n.setTrust("O", "T", 100);
			subscribe();

			append("O is deleted, the Scores are sorted here", deleteOwn("O"));
			mWoT.restoreOwnIdentity(new FreenetURI(Keys.INSERT_O));
			append("O is restored");
		});
	}

	/** A new own identity trusts the seed identities in the order of the list in the code. The
	 *  Scores of all of them are computed afterwards, in the order of GetIdentities. */
	@Test public void testCreationWithSeedIdentities() throws Exception {
		check("seed-identities", () -> {
			Field field = WebOfTrustInterface.class.getDeclaredField("SEED_IDENTITIES");
			field.setAccessible(true);
			String[] seeds = (String[])field.get(null);
			for(int i = 0; i < seeds.length; ++i)
				n.declareKey("Seed" + (i + 1), seeds[i]);
			add(numbered("Seed", seeds.length));
			subscribe();

			createOwn(1);
			List<String> events = mClient.takeEvents();
			int count = seeds.length;
			List<String> expected = new ArrayList<String>();
			for(String name : n.getIdentities()) {
				if(!name.equals("O"))
					expected.add("O>" + name);
			}
			int firstScore = events.size() - count;
			assertEquals(expected, objects(events.subList(firstScore, events.size())));
			Collections.sort(events.subList(firstScore, events.size()));
			append("O is created, the Scores of the seed identities are sorted here", events);
		});
	}

	/** Each client has its own notifications. If one of them has disconnected, the other one still
	 *  gets all of its notifications. */
	@Test public void testSecondClientWhichDisconnected() throws Exception {
		start(0);
		createOwn(1);
		add(List.of("H"));
		n.setTrust("O", "H", 100);
		n.declare("T1", "T2", "T3");
		subscribe();
		SubscriptionManager manager = mWoT.getSubscriptionManager();
		UUID unknown = new UUID(0, 2);
		assertNotEquals(unknown, mClient.getClientID());
		manager.subscribeToIdentities(unknown);
		manager.subscribeToTrusts(unknown);
		manager.subscribeToScores(unknown);
		int synchronization = manager.getPendingNotificationAmount();
		// Begin and end of 3 subscriptions, 2 identities, 1 trust, 2 Scores
		assertEquals(11, synchronization);

		n.publish("H", 1, "T1=1", "T2=2", "T3=3");
		// 3 identities, 3 trusts, 3 Scores, and H itself
		assertEquals(synchronization + 2 * 10, manager.getPendingNotificationAmount());
		manager.run();
		assertEquals(10, mClient.takeReceived().size());
		assertEquals(0, manager.getPendingNotificationAmount());

		n.publish("H", 2, "T1=1", "T2=2", "T3=100");
		// The disconnected client was deleted, so only 3 trusts (their edition changed), 1 Score
		// and H itself are stored.
		assertEquals(5, manager.getPendingNotificationAmount());
		manager.run();
		assertEquals(5, mClient.takeReceived().size());
	}

	/** @return "Truster&gt;Trustee" of the Score or Trust of each event. */
	private static List<String> objects(List<String> events) {
		List<String> result = new ArrayList<String>();
		for(String event : events)
			result.add(event.substring(event.indexOf(' ') + 1, event.indexOf(':')));
		return result;
	}

}
