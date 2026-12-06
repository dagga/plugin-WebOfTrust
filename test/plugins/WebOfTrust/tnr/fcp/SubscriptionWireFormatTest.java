/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.fcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.SubscriptionManager;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.tnr.CanonicalDump;
import plugins.WebOfTrust.tnr.GoldenFiles;
import plugins.WebOfTrust.tnr.Keys;
import plugins.WebOfTrust.ui.fcp.FCPClientReferenceImplementation;
import freenet.clients.fcp.FCPPluginMessage;
import freenet.support.SimpleFieldSet;

/**
 * Non-regression test (TNR) of the wire format of the event notifications which the
 * {@link SubscriptionManager} sends to FCP clients which have subscribed to Identities, Trusts or
 * Scores: BeginSynchronizationEvent, ObjectChangedEvent, EndSynchronizationEvent.
 *
 * In opposite to SubscriptionManagerFCPTest, the raw SimpleFieldSets are compared with golden
 * files in test/fixtures/fcp/, without parsing them with {@link FCPClientReferenceImplementation},
 * so a symmetric change of the serializer and the parser is noticed. It runs without a node, see
 * {@link CapturingFcpClient}.
 *
 * The notifications of one deployment are sorted by their text in the golden file because their
 * order partly depends on the order of database queries, which differs between JVMs. The order
 * which matters to clients (BeginSynchronizationEvent, the objects, EndSynchronizationEvent for
 * each subscription) is checked separately. */
public final class SubscriptionWireFormatTest extends AbstractJUnit4BaseTest {

	private static final String[] TYPES = { "Identities", "Trusts", "Scores" };

	private WebOfTrust mWoT;

	private FcpFixture f;

	private FcpHarness h;

	private CapturingFcpClient mClient;

	private boolean mLogMINOR;

	private final Map<String, String> mSubscriptionIDs = new HashMap<String, String>();

	@Before public void setUp() throws Exception {
		mLogMINOR = FcpHarness.setLogMINOR(false);
		mWoT = constructEmptyWebOfTrust();
		f = FcpFixture.populate(mWoT);
		h = new FcpHarness(mWoT);
		mClient = new CapturingFcpClient(FcpHarness.CONNECTION_ID);
		mClient.install(mWoT);
	}

	@After public void tearDown() {
		FcpHarness.setLogMINOR(mLogMINOR);
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private void subscribeToAll() {
		for(String type : TYPES) {
			FCPPluginMessage reply = h.exchange("Subscribe to " + type, mClient.getConnection(),
				FcpHarness.sfs("Message", "Subscribe", "To", type));
			assertTrue(reply.success);
			String id = reply.params.get("SubscriptionID");
			mSubscriptionIDs.put(type, id);
			h.addReplacement(id, "<SubscriptionID " + type + ">");
		}
	}

	/** Deploys the pending notifications to the client, see {@link CapturingFcpClient}.
	 *  @return The messages which the client received. */
	private List<FCPPluginMessage> deployNotifications() {
		mWoT.getSubscriptionManager().run();
		List<FCPPluginMessage> received = mClient.takeReceived();
		for(FCPPluginMessage m : received) {
			assertFalse(m.isReplyMessage());
			assertNull(m.data);
		}
		return received;
	}

	/** Appends the given messages to the transcript, sorted by their text. */
	private void appendMessages(String title, List<FCPPluginMessage> messages) {
		List<String> blocks = new ArrayList<String>(messages.size());
		for(FCPPluginMessage m : messages)
			blocks.add(h.formatMessage(m));
		Collections.sort(blocks);
		h.append("# " + title + ": " + messages.size() + " messages, sorted");
		for(String block : blocks)
			h.append("### " + firstLineValue(block, "Message=") + "\n" + block);
	}

	private static String firstLineValue(String block, String prefix) {
		for(String line : block.split("\n")) {
			if(line.startsWith(prefix))
				return line.substring(prefix.length());
		}
		return "?";
	}

	/** Checks the order of a synchronization: for each subscription a
	 *  BeginSynchronizationEvent, the ObjectChangedEvents, an EndSynchronizationEvent.
	 *  @return The number of ObjectChangedEvents of each type, in the order of {@link #TYPES}. */
	private static int[] checkSynchronizationOrder(List<FCPPluginMessage> messages) {
		int[] counts = new int[TYPES.length];
		int i = 0;
		for(int t = 0; t < TYPES.length; ++t) {
			SimpleFieldSet begin = messages.get(i++).params;
			assertEquals("BeginSynchronizationEvent", begin.get("Message"));
			assertEquals(TYPES[t], begin.get("To"));
			while(messages.get(i).params.get("Message").equals("ObjectChangedEvent")) {
				assertEquals(TYPES[t], messages.get(i).params.get("SubscriptionType"));
				++counts[t];
				++i;
			}
			SimpleFieldSet end = messages.get(i++).params;
			assertEquals("EndSynchronizationEvent", end.get("Message"));
			assertEquals(TYPES[t], end.get("To"));
			// The VersionID of the Begin and End event is the same
			assertEquals(begin.get("VersionID"), end.get("VersionID"));
		}
		assertEquals(messages.size(), i);
		return counts;
	}

	/** The synchronization after subscribing: the complete database. */
	@Test public void testSynchronization() throws Exception {
		subscribeToAll();
		List<FCPPluginMessage> sync = deployNotifications();
		int[] counts = checkSynchronizationOrder(sync);
		assertEquals(mWoT.getAllIdentities().size(), counts[0]);
		assertEquals(mWoT.getAllTrusts().size(), counts[1]);
		assertEquals(mWoT.getAllScores().size(), counts[2]);
		appendMessages("Synchronization", sync);

		assertEquals(0, deployNotifications().size());
		GoldenFiles.assertMatches("fcp/SubscriptionEvents-synchronization.txt",
			h.getTranscript());
	}

	/** The ObjectChangedEvents after changes of the database. */
	@Test public void testChangeEvents() throws Exception {
		subscribeToAll();
		checkSynchronizationOrder(deployNotifications());

		h.exchange("New trust", "Message", "SetTrust",
			"Truster", f.O, "Trustee", f.N, "Value", "10", "Comment", "N is new");
		h.exchange("Changed trust", "Message", "SetTrust",
			"Truster", f.O, "Trustee", f.C, "Value", "-30", "Comment", "Carol became bad");
		h.exchange("Removed trust", "Message", "RemoveTrust", "Truster", f.O, "Trustee", f.M1);
		h.exchange("Changed own identity", "Message", "AddContext",
			"Identity", f.A, "Context", "Freemail");
		appendMessages("Events of the above changes", deployNotifications());

		h.append("# Import of edition 4 of S: new property, new trust to N, trust to M3 removed");
		FcpFixture.importXML(mWoT, FcpFixture.withEdition(Keys.REQUEST_S, 4),
			  "<Identity Version=\"1\" Name=\"Seed\" PublishesTrustList=\"true\">"
			+ "<Context Name=\"Freetalk\"/>"
			+ "<Context Name=\"Introduction\"/>"
			+ "<Property Name=\"IntroductionPuzzleCount\" Value=\"10\"/>"
			+ "<Property Name=\"Freetalk.Version\" Value=\"3\"/>"
			+ "<TrustList>"
			+ "<Trust Identity=\"" + FcpFixture.withEdition(Keys.REQUEST_O, 0) + "\" Value=\"80\" Comment=\"Owner is nice\"/>"
			+ "<Trust Identity=\"" + FcpFixture.withEdition(Keys.REQUEST_C, 1) + "\" Value=\"-20\" Comment=\"Carol spams sometimes\"/>"
			+ "<Trust Identity=\"" + FcpFixture.withEdition(Keys.REQUEST_M2, 5) + "\" Value=\"40\" Comment=\"M2 via S\"/>"
			+ "<Trust Identity=\"" + FcpFixture.withEdition(FcpFixture.REQUEST_N, 1) + "\" Value=\"5\" Comment=\"N via S\"/>"
			+ "</TrustList>"
			+ "</Identity>");
		appendMessages("Events of the import", deployNotifications());

		h.append("# Unsubscribe from Trusts and Scores, then change a trust: only Identities "
			+ "events remain, and none for a trust change");
		h.exchange("Unsubscribe from Trusts", null, FcpHarness.sfs("Message", "Unsubscribe",
			"SubscriptionID", subscriptionID("Trusts")));
		h.exchange("Unsubscribe from Scores", null, FcpHarness.sfs("Message", "Unsubscribe",
			"SubscriptionID", subscriptionID("Scores")));
		h.exchange("Changed trust", "Message", "SetTrust",
			"Truster", f.O, "Trustee", f.N, "Value", "20", "Comment", "N is better");
		h.exchange("Changed own identity", "Message", "SetProperty",
			"Identity", f.A, "Property", "Freemail.Version", "Value", "1");
		appendMessages("Events after unsubscribing", deployNotifications());

		h.append("# CanonicalDump at the end");
		h.append(new CanonicalDump().dump(mWoT));
		GoldenFiles.assertMatches("fcp/SubscriptionEvents-changes.txt", h.getTranscript());
	}

	private String subscriptionID(String type) {
		return mSubscriptionIDs.get(type);
	}

}
