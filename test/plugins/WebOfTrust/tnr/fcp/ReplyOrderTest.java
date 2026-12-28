/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.fcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static plugins.WebOfTrust.tnr.fcp.NamedNetwork.numbered;
import static plugins.WebOfTrust.tnr.fcp.NamedNetwork.trusts;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Random;
import java.util.function.Predicate;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.introduction.IntroductionPuzzle;
import plugins.WebOfTrust.introduction.IntroductionPuzzle.PuzzleType;
import plugins.WebOfTrust.introduction.IntroductionPuzzleStore;
import plugins.WebOfTrust.tnr.IdentityXml;
import plugins.WebOfTrust.tnr.Keys;
import freenet.clients.fcp.FCPPluginMessage;
import freenet.keys.FreenetURI;
import freenet.support.SimpleFieldSet;

/**
 * Non-regression test (TNR) of the order of the entries of FCP replies.
 *
 * The queries for most of them are not sorted. db4o returns the objects in the order of their
 * internal IDs, which are addresses in the database file. As it uses free space again, this is
 * NOT the order in which the objects were created. It even differs between Java versions, so
 * clients cannot rely on a particular order. But they can rely on this, which is tested here:
 *
 * - There is one order of all objects, and all unsorted queries follow it. So each reply which
 *   contains only some of the objects has them in the same order as the reply with all of them.
 * - Changing an object does not move it. Adding and deleting objects does not change the order of
 *   the other ones. Neither does a restart.
 *
 * With a database which sorts by an ID which is never used again and is given in the order of
 * creation, this is the case as well. */
public final class ReplyOrderTest extends AbstractJUnit4BaseTest {

	private static final List<String> OWN = List.of("O", "A", "B");

	/** Number of the non-own identities T1, T2, ... */
	private static final int OTHERS = 24;

	private WebOfTrust mWoT;

	private NamedNetwork n;

	/** Creates a database whose free space was used again. */
	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		n = new NamedNetwork(mWoT);
		n.add(numbered("T", OTHERS / 2));
		n.createOwn("O", Keys.INSERT_O);
		n.createOwn("A", Keys.INSERT_A);
		for(String trustee : numbered("T", OTHERS / 2))
			n.setTrust("O", trustee, 100);
		n.publish("T1", 1, trusts(numbered("T", OTHERS).subList(1, 10), 60));
		for(String trustee : numbered("T", OTHERS / 2).subList(3, 9))
			n.removeTrust("O", trustee);
		n.createOwn("B", Keys.INSERT_B);
		n.add(numbered("T", OTHERS).subList(OTHERS / 2, OTHERS));
		n.publish("T2", 1, trusts(numbered("T", OTHERS).subList(5, 20), -40));
		n.publish("T3", 1, trusts(List.of("O", "A", "T1", "T21", "T22"), 0));
		n.setTrust("A", "O", 80);
		n.setTrust("B", "T20", 5);
		n.setTrust("B", "O", -5);
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private static List<String> filter(List<String> list, Predicate<String> filter) {
		List<String> result = new ArrayList<String>(list);
		result.removeIf(filter.negate());
		return result;
	}

	private static String truster(String pair) {
		return pair.substring(0, pair.indexOf('>'));
	}

	private static String trustee(String pair) {
		return pair.substring(pair.indexOf('>') + 1);
	}

	/** Checks that all replies which contain only some of the objects follow the order of the
	 *  ones which contain all of them. */
	private void checkOneOrder() throws Exception {
		List<String> identities = n.getIdentities();
		List<String> trusts = n.getTrusts();
		List<String> scores = n.getScores();
		assertEquals(OWN.size() + OTHERS, identities.size());

		assertEquals(identities, n.getIdentities());
		assertEquals(trusts, n.getTrusts());
		assertEquals(scores, n.getScores());

		assertEquals(filter(identities, OWN::contains), n.getOwnIdentities());
		// All own identities publish a trust list, thus have this context.
		assertEquals(filter(identities, OWN::contains), n.getIdentities("Introduction"));

		for(String identity : identities) {
			List<String> trusters = new ArrayList<String>();
			List<String> trustees = new ArrayList<String>();
			for(String trust : trusts) {
				if(trustee(trust).equals(identity))
					trusters.add(truster(trust));
				if(truster(trust).equals(identity))
					trustees.add(trustee(trust));
			}
			assertEquals(trusters, n.getTrusters(identity));
			assertEquals(trustees, n.getTrustees(identity));
		}

		// The Scores of own identities are not part of GetIdentitiesByScore
		List<String> nonOwn = filter(scores, score -> !OWN.contains(trustee(score)));
		checkIdentitiesByScore(null, nonOwn);
		for(String own : OWN)
			checkIdentitiesByScore(own, filter(nonOwn, score -> truster(score).equals(own)));
	}

	private void checkIdentitiesByScore(String truster, List<String> scores) {
		assertEquals(filter(scores, score -> value(score) >= 0),
			n.getIdentitiesByScore(truster, "+"));
		assertEquals(filter(scores, score -> value(score) < 0),
			n.getIdentitiesByScore(truster, "-"));
		assertEquals(filter(scores, score -> value(score) == 0),
			n.getIdentitiesByScore(truster, "0"));
	}

	private int value(String score) {
		return n.getScore(truster(score), trustee(score));
	}

	@Test public void testAllRepliesHaveTheSameOrder() throws Exception {
		assertTrue(n.getTrusts().size() > 30);
		for(String selection : List.of("+", "-", "0"))
			assertTrue(selection, n.getIdentitiesByScore(null, selection).size() > 1);
		checkOneOrder();
	}

	/** The synchronization of a new subscription has the same order as the replies. */
	@Test public void testSynchronization() throws Exception {
		CapturingFcpClient client = new CapturingFcpClient(FcpHarness.CONNECTION_ID);
		client.install(mWoT);
		for(String type : List.of("Identities", "Trusts", "Scores")) {
			mWoT.getFCPInterface().handlePluginFCPMessage(client.getConnection(),
				FCPPluginMessage.construct(
					FcpHarness.sfs("Message", "Subscribe", "To", type), null));
		}
		mWoT.getSubscriptionManager().run();

		List<String> expected = new ArrayList<String>();
		expected.addAll(n.getIdentities());
		expected.addAll(n.getTrusts());
		expected.addAll(n.getScores());

		List<String> received = new ArrayList<String>();
		for(FCPPluginMessage message : client.takeReceived()) {
			SimpleFieldSet object = message.params.subset("After");
			if(object == null)
				continue; // Begin or end of a synchronization
			String type = message.params.get("SubscriptionType");
			received.add(type.equals("Identities") ? n.name(object.get("Identities.0.ID"))
				: n.name(object.get(type + ".0.Truster")) + ">"
					+ n.name(object.get(type + ".0.Trustee")));
		}
		assertEquals(expected, received);
	}

	@Test public void testChangesDoNotMoveObjects() throws Exception {
		List<String> identities = n.getIdentities();
		List<String> trusts = n.getTrusts();
		List<String> scores = n.getScores();

		// Larger objects than before, so the database cannot store them at the same place.
		String large = String.join("", Collections.nCopies(200, "large"));
		for(String own : OWN) {
			mWoT.addContext(n.id(own), "SomeContext");
			mWoT.setProperty(n.id(own), "Property", large);
		}
		for(String trustee : n.getTrustees("O"))
			mWoT.setTrust(n.id("O"), n.id(trustee), (byte)90, large.substring(0, 200));
		n.publish("T2", 2, trusts(numbered("T", OTHERS).subList(5, 20), 30));

		assertEquals(identities, n.getIdentities());
		assertEquals(trusts, n.getTrusts());
		assertEquals(scores, n.getScores());
		checkOneOrder();
	}

	@Test public void testNewAndDeletedObjectsDoNotMoveOthers() throws Exception {
		List<String> trusts = n.getTrusts();
		List<String> scores = n.getScores();

		n.removeTrust("O", "T2");
		n.removeTrust("O", "T10");
		n.setTrust("B", "T24", 100);
		n.setTrust("B", "T23", 100);
		n.publish("T1", 2, trusts(numbered("T", OTHERS).subList(4, 15), 60));

		List<String> newTrusts = n.getTrusts();
		List<String> newScores = n.getScores();
		List<String> keptTrusts = filter(trusts, newTrusts::contains);
		assertTrue(keptTrusts.size() < trusts.size() && keptTrusts.size() < newTrusts.size());
		assertEquals(keptTrusts, filter(newTrusts, trusts::contains));
		assertEquals(filter(scores, newScores::contains), filter(newScores, scores::contains));
		checkOneOrder();
	}

	/** Deleting an own identity replaces it, its trusts and the Scores which it received by new
	 *  objects. The other ones keep their order. */
	@Test public void testDeletionAndRestoringOfOwnIdentity() throws Exception {
		List<String> identities = n.getIdentities();
		List<String> trusts = n.getTrusts();
		Predicate<String> notO = name -> !name.equals("O");
		Predicate<String> trustWithoutO
			= trust -> !truster(trust).equals("O") && !trustee(trust).equals("O");

		mWoT.deleteOwnIdentity(n.id("O"));
		assertEquals(filter(identities, notO), filter(n.getIdentities(), notO));
		assertEquals(filter(trusts, trustWithoutO), filter(n.getTrusts(), trustWithoutO));
		assertEquals(filter(n.getIdentities(), List.of("A", "B")::contains),
			n.getOwnIdentities());

		mWoT.restoreOwnIdentity(new FreenetURI(Keys.INSERT_O));
		assertEquals(filter(identities, notO), filter(n.getIdentities(), notO));
		assertEquals(filter(trusts, trustWithoutO), filter(n.getTrusts(), trustWithoutO));
		checkOneOrder();
	}

	@Test public void testRestart() throws Exception {
		List<String> identities = n.getIdentities();
		List<String> trusts = n.getTrusts();
		List<String> scores = n.getScores();

		String file = mWoT.getDatabaseFile().toString();
		mWoT.terminate();
		mWoT = new WebOfTrust(file);
		n = new NamedNetwork(mWoT, n);

		assertEquals(identities, n.getIdentities());
		assertEquals(trusts, n.getTrusts());
		assertEquals(scores, n.getScores());
		checkOneOrder();
	}

	/** GetIntroductionPuzzles returns the puzzles which are valid for the longest time first, and
	 *  only one of each inserter. */
	@Test public void testPuzzles() throws Exception {
		// The own identity B is not trusted by the inserters.
		List<String> inserters = List.of("T21", "T22", "T23", "T24", "T20");
		for(String inserter : inserters) {
			n.setTrust("B", inserter, 10);
			new IdentityXml("Inserter", false).context("Introduction")
				.importAs(mWoT, n.requestURI(inserter), 1);
		}

		List<int[]> puzzles = new ArrayList<int[]>();
		for(int inserter = 0; inserter < inserters.size(); ++inserter) {
			// 5 to 1 days for the first puzzle, less for the second one.
			puzzles.add(new int[] { inserter, 0, 24 * (inserters.size() - inserter) });
			puzzles.add(new int[] { inserter, 1, 24 * (inserters.size() - inserter) - 12 });
		}
		Collections.shuffle(puzzles, new Random(1));
		long now = System.currentTimeMillis();
		for(int[] puzzle : puzzles)
			storePuzzle(inserters.get(puzzle[0]), puzzle[1], now, puzzle[2]);

		FcpFixture.installIntroductionClient(mWoT);
		try {
			SimpleFieldSet reply = getPuzzles(10);
			List<String> result = new ArrayList<String>();
			for(int i = 0; i < Integer.parseInt(reply.get("Amount")); ++i)
				result.add(n.name(reply.get("Puzzle" + i).split("@")[1]));
			assertEquals(inserters, result);
			for(int i = 0; i < result.size(); ++i)
				assertEquals(puzzleID(inserters.get(i), 0), reply.get("Puzzle" + i));

			reply = getPuzzles(2);
			assertEquals("2", reply.get("Amount"));
			assertEquals(puzzleID("T21", 0), reply.get("Puzzle0"));
			assertEquals(puzzleID("T22", 0), reply.get("Puzzle1"));
		} finally {
			FcpFixture.uninstallIntroductionClient(mWoT);
		}
	}

	private SimpleFieldSet getPuzzles(int amount) {
		return n.request("Message", "GetIntroductionPuzzles", "Identity", n.id("B"),
			"Type", "Captcha", "Amount", "" + amount);
	}

	private String puzzleID(String inserter, int index) {
		return "00000000-0000-0000-0000-00000000000" + index + "@" + n.id(inserter);
	}

	private void storePuzzle(String inserter, int index, long now, int validHours)
			throws Exception {
		IntroductionPuzzleStore store = mWoT.getIntroductionPuzzleStore();
		synchronized(mWoT) {
			store.storeAndCommit(new IntroductionPuzzle(mWoT, n.get(inserter),
				puzzleID(inserter, index), PuzzleType.Captcha, "image/jpeg", new byte[] { 1 },
				new Date(now), new Date(now + validHours * 60L * 60 * 1000), index));
		}
	}

}
