/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.fcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.UUID;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.IdentityID;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.tnr.CanonicalDump;
import plugins.WebOfTrust.tnr.GoldenFiles;
import plugins.WebOfTrust.tnr.Keys;
import plugins.WebOfTrust.ui.fcp.FCPInterface;
import freenet.clients.fcp.FCPPluginConnection;
import freenet.clients.fcp.FCPPluginMessage;
import freenet.keys.FreenetURI;

/**
 * Non-regression test (TNR) of the FCP API of WoT, which is used by client plugins such as
 * Freetalk, Sone and Freemail: For each of the 28 messages which {@link FCPInterface} handles,
 * sends requests to a fixed database (see {@link FcpFixture}) and compares the complete replies
 * with golden files in test/fixtures/fcp/. For messages which modify the database, the golden
 * file also contains the {@link CanonicalDump} of the database afterwards.
 *
 * Deprecated reply fields are pinned as well because clients may still use them.
 * The format of the golden files is described at {@link FcpHarness}.
 *
 * To update the golden files after an intended change, see {@link GoldenFiles}. */
public final class FcpGoldenTest extends AbstractJUnit4BaseTest {

	/** See {@link #testGetIdentitiesByScore()}. */
	private static final String MIXED_IDENTITY_FIELDS = "^(Contexts|Properties)\\.[0-9]+\\..*$";

	private WebOfTrust mWoT;

	private FcpFixture f;

	private FcpHarness h;

	private boolean mLogMINOR;

	@Before public void setUp() throws Exception {
		// The output depends on whether the FCPInterface logs at level MINOR, see
		// testDeprecatedFieldMarkers().
		mLogMINOR = FcpHarness.setLogMINOR(false);
		mWoT = constructEmptyWebOfTrust();
		f = FcpFixture.populate(mWoT);
		h = new FcpHarness(mWoT);
	}

	@After public void tearDown() throws Exception {
		FcpFixture.uninstallIntroductionClient(mWoT);
		FcpHarness.setLogMINOR(mLogMINOR);
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private String dump() {
		return new CanonicalDump().dump(mWoT);
	}

	/** Appends the CanonicalDump of the database to the transcript and compares the transcript
	 *  with the golden file. */
	private void assertGoldenWithDump(String file) {
		h.append("# CanonicalDump after the above messages");
		h.append(dump());
		assertGolden(file);
	}

	private void assertGolden(String file) {
		GoldenFiles.assertMatches("fcp/" + file, h.getTranscript());
	}

	/** Pins the fixture itself so a change of the test database is noticed separately from
	 *  changes of the FCP replies. */
	@Test public void testFixtureDatabase() throws Exception {
		h.append("# IDs");
		h.append("O=" + f.O + "\nA=" + f.A + "\nS=" + f.S + "\nC=" + f.C + "\nM1=" + f.M1
			+ "\nM2=" + f.M2 + "\nM3=" + f.M3 + "\nN=" + f.N);
		h.append(dump());
		assertGolden("_database.txt");
	}

	// Read-only messages

	@Test public void testPing() {
		h.exchange("Ping", "Message", "Ping");
		assertGolden("Ping.txt");
	}

	@Test public void testRandomName() throws Exception {
		h.setExtraMaskedKeys("Name");
		FCPPluginMessage reply = h.exchange("RandomName", "Message", "RandomName");
		Identity.validateNickname(reply.params.get("Name")); // Throws if invalid
		assertGolden("RandomName.txt");
	}

	@Test public void testGetTrust() {
		h.exchange("Own identity trusts remote identity", "Message", "GetTrust",
			"Truster", f.O, "Trustee", f.S);
		h.exchange("Negative trust", "Message", "GetTrust", "Truster", f.O, "Trustee", f.M1);
		h.exchange("Trust from a remote identity, imported from its XML",
			"Message", "GetTrust", "Truster", f.S, "Trustee", f.M2);
		h.exchange("Trust value 0 with empty comment",
			"Message", "GetTrust", "Truster", f.S, "Trustee", f.M3);
		h.exchange("Own identity trusts own identity",
			"Message", "GetTrust", "Truster", f.A, "Trustee", f.O);
		h.exchange("No trust", "Message", "GetTrust", "Truster", f.O, "Trustee", f.N);
		h.exchange("Valid but unknown IDs: no error, Nonexistent",
			"Message", "GetTrust", "Truster", f.O, "Trustee", idOf(FcpFixture.REQUEST_UNKNOWN));
		assertGolden("GetTrust.txt");
	}

	@Test public void testGetTrustErrors() {
		h.exchange("Invalid truster ID", "Message", "GetTrust", "Truster", "abc",
			"Trustee", f.S);
		h.exchange("Missing Trustee", "Message", "GetTrust", "Truster", f.O);
		h.exchange("Missing Truster", "Message", "GetTrust", "Trustee", f.S);
		assertGolden("GetTrust-errors.txt");
	}

	@Test public void testGetScore() {
		h.exchange("Directly trusted", "Message", "GetScore", "Truster", f.O, "Trustee", f.S);
		h.exchange("Rank 2, via the trust list of S",
			"Message", "GetScore", "Truster", f.O, "Trustee", f.M2);
		h.exchange("Distrusted", "Message", "GetScore", "Truster", f.O, "Trustee", f.M1);
		h.exchange("Own identity itself", "Message", "GetScore", "Truster", f.O, "Trustee", f.O);
		h.exchange("Score of another own identity", "Message", "GetScore",
			"Truster", f.A, "Trustee", f.O);
		h.exchange("Via another own identity", "Message", "GetScore",
			"Truster", f.A, "Trustee", f.S);
		h.exchange("Not in the trust tree", "Message", "GetScore",
			"Truster", f.O, "Trustee", f.N);
		assertGolden("GetScore.txt");
	}

	@Test public void testGetScoreErrors() {
		h.exchange("Truster is not an own identity", "Message", "GetScore",
			"Truster", f.S, "Trustee", f.O);
		h.exchange("Unknown trustee", "Message", "GetScore",
			"Truster", f.O, "Trustee", idOf(FcpFixture.REQUEST_UNKNOWN));
		h.exchange("Missing Trustee", "Message", "GetScore", "Truster", f.O);
		assertGolden("GetScore-errors.txt");
	}

	@Test public void testGetIdentity() {
		h.exchange("Own identity without truster", "Message", "GetIdentity", "Identity", f.O);
		h.exchange("Fetched remote identity with truster", "Message", "GetIdentity",
			"Identity", f.S, "Truster", f.O);
		h.exchange("Fetched remote identity without trust list, rated by two own identities",
			"Message", "GetIdentity", "Identity", f.C, "Truster", f.A);
		h.exchange("Identity created from a trust list, no direct trust", "Message",
			"GetIdentity", "Identity", f.M2, "Truster", f.O);
		h.exchange("Never fetched: no nickname", "Message", "GetIdentity",
			"Identity", f.M1, "Truster", f.O);
		h.exchange("Without trust and score", "Message", "GetIdentity",
			"Identity", f.N, "Truster", f.O);
		h.exchange("Own identity with itself as truster", "Message", "GetIdentity",
			"Identity", f.A, "Truster", f.A);
		assertGolden("GetIdentity.txt");
	}

	@Test public void testGetIdentityErrors() {
		h.exchange("Unknown identity", "Message", "GetIdentity",
			"Identity", idOf(FcpFixture.REQUEST_UNKNOWN));
		h.exchange("Truster is not an own identity", "Message", "GetIdentity",
			"Identity", f.O, "Truster", f.S);
		h.exchange("Missing Identity", "Message", "GetIdentity", "Truster", f.O);
		assertGolden("GetIdentity-errors.txt");
	}

	@Test public void testGetOwnIdentities() {
		h.exchange("GetOwnIdentities", "Message", "GetOwnIdentities");
		assertGolden("GetOwnIdentities.txt");
	}

	@Test public void testGetIdentities() {
		h.exchange("All, without Context", "Message", "GetIdentities");
		h.exchange("Context Sone", "Message", "GetIdentities", "Context", "Sone");
		h.exchange("Unknown context", "Message", "GetIdentities", "Context", "NoSuchContext");
		assertGolden("GetIdentities.txt");

		// Empty context = all
		FcpHarness h2 = new FcpHarness(mWoT);
		FCPPluginMessage all1 = h.exchange("", "Message", "GetIdentities");
		FCPPluginMessage all2 = h2.exchange("", "Message", "GetIdentities", "Context", "");
		assertEquals(h.sortedLines(all1.params, true), h2.sortedLines(all2.params, true));
	}

	@Test public void testGetTrusts() {
		h.exchange("GetTrusts", "Message", "GetTrusts");
		assertGolden("GetTrusts.txt");
	}

	@Test public void testGetScores() {
		h.exchange("GetScores", "Message", "GetScores");
		assertGolden("GetScores.txt");
	}

	@Test public void testGetIdentitiesByScore() {
		// CURRENT BEHAVIOUR, looks like a bug: "Identities.Amount", "Scores.Amount" and
		// "Trusts.Amount" are always 1 if there is at least one result while "Amount" is correct:
		// handleGetIdentitiesByScore() calls sfs.put("Identities.Amount", i), which does not
		// overwrite the "1" set by addIdentityFields() (SimpleFieldSet.put() silently keeps the
		// old value of keys containing a "."), and nothing overwrites the "1" of handleGetScore()
		// and handleGetTrust().
		// Also, the non-deprecated fields "Contexts.N.Name" / "Properties.N.*" without prefix
		// are added by the deprecated addIdentityFields(sfs, identity, "", suffix) without the
		// suffix, so the identities overwrite each other's values there. Which identity wins
		// depends on the order of the database query, which differs between JVMs, so the values
		// are masked.
		// Selection "+" includes score 0 (documented at WebOfTrust.getIdentitiesByScore()).
		h.setMaskedKeyPattern(MIXED_IDENTITY_FIELDS);
		h.exchange("Positive, all contexts", "Message", "GetIdentitiesByScore",
			"Truster", f.O, "Selection", "+", "Context", "");
		h.exchange("Negative", "Message", "GetIdentitiesByScore",
			"Truster", f.O, "Selection", "-", "Context", "");
		h.exchange("Zero", "Message", "GetIdentitiesByScore",
			"Truster", f.O, "Selection", "0", "Context", "");
		h.exchange("Positive, context Freetalk, with trust values", "Message",
			"GetIdentitiesByScore", "Truster", f.O, "Selection", " + ", "Context", "Freetalk",
			"WantTrustValues", "true");
		h.exchange("Without truster: scores of all own identities", "Message",
			"GetIdentitiesByScore", "Selection", "+", "Context", "Sone",
			"WantTrustValues", "true");
		h.exchange("Negative, other own identity, with trust values", "Message",
			"GetIdentitiesByScore", "Truster", f.A, "Selection", "-", "Context", "",
			"WantTrustValues", "true");
		assertGolden("GetIdentitiesByScore.txt");
	}

	@Test public void testGetIdentitiesByScoreErrors() {
		// CURRENT BEHAVIOUR, looks like a bug: The error message reports the selection as "0"
		// instead of the invalid value because FCPInterface.handleGetIdentitiesByScore() formats
		// the variable "select" instead of "selectString".
		h.exchange("Invalid selection", "Message", "GetIdentitiesByScore",
			"Truster", f.O, "Selection", "x", "Context", "");
		h.exchange("Missing Context", "Message", "GetIdentitiesByScore",
			"Truster", f.O, "Selection", "+");
		h.exchange("Truster is not an own identity", "Message", "GetIdentitiesByScore",
			"Truster", f.S, "Selection", "+", "Context", "");
		h.setMaskedKeyPattern(MIXED_IDENTITY_FIELDS); // See testGetIdentitiesByScore()
		h.exchange("Invalid WantTrustValues is treated as false", "Message",
			"GetIdentitiesByScore", "Truster", f.O, "Selection", "+", "Context", "",
			"WantTrustValues", "maybe");
		assertGolden("GetIdentitiesByScore-errors.txt");
	}

	@Test public void testGetTrusters() {
		h.exchange("Trusters of C, all contexts", "Message", "GetTrusters",
			"Identity", f.C, "Context", "");
		h.exchange("Trusters of O (own and remote)", "Message", "GetTrusters",
			"Identity", f.O, "Context", "");
		h.exchange("Trusters of C with context Freetalk", "Message", "GetTrusters",
			"Identity", f.C, "Context", "Freetalk");
		h.exchange("No trusters", "Message", "GetTrusters", "Identity", f.N, "Context", "");
		h.exchange("Unknown identity", "Message", "GetTrusters",
			"Identity", idOf(FcpFixture.REQUEST_UNKNOWN), "Context", "");
		h.exchange("Missing Context", "Message", "GetTrusters", "Identity", f.C);
		assertGolden("GetTrusters.txt");
	}

	@Test public void testGetTrustees() {
		// CURRENT BEHAVIOUR, looks like a bug: The ContextsN / PropertiesN fields of each trustee
		// contain the contexts and properties of the truster, not of the trustee
		// (FCPInterface.handleGetTrustees() uses trust.getTruster() for them).
		// The filtering by Context uses the trustee as expected.
		h.exchange("Trustees of O, all contexts", "Message", "GetTrustees",
			"Identity", f.O, "Context", "");
		h.exchange("Trustees of S (remote, from its XML)", "Message", "GetTrustees",
			"Identity", f.S, "Context", "");
		h.exchange("Trustees of O with context Sone", "Message", "GetTrustees",
			"Identity", f.O, "Context", "Sone");
		h.exchange("No trustees", "Message", "GetTrustees", "Identity", f.C, "Context", "");
		h.exchange("Unknown identity", "Message", "GetTrustees",
			"Identity", idOf(FcpFixture.REQUEST_UNKNOWN), "Context", "");
		h.exchange("Missing Context", "Message", "GetTrustees", "Identity", f.O);
		assertGolden("GetTrustees.txt");
	}

	@Test public void testGetTrustersCount() {
		for(String id : new String[] { f.C, f.O, f.N }) {
			h.exchange("All of " + nameOf(id), "Message", "GetTrustersCount", "Identity", id);
			for(String selection : new String[] { "+", "-", "0" }) {
				h.exchange("Selection " + selection + " of " + nameOf(id),
					"Message", "GetTrustersCount", "Identity", id, "Selection", selection);
			}
		}
		h.exchange("Invalid selection", "Message", "GetTrustersCount",
			"Identity", f.C, "Selection", "x");
		h.exchange("Unknown identity", "Message", "GetTrustersCount",
			"Identity", idOf(FcpFixture.REQUEST_UNKNOWN));
		assertGolden("GetTrustersCount.txt");
	}

	@Test public void testGetTrusteesCount() {
		for(String id : new String[] { f.O, f.S, f.C }) {
			h.exchange("All of " + nameOf(id), "Message", "GetTrusteesCount", "Identity", id);
			for(String selection : new String[] { "+", "-", "0" }) {
				h.exchange("Selection " + selection + " of " + nameOf(id),
					"Message", "GetTrusteesCount", "Identity", id, "Selection", selection);
			}
		}
		h.exchange("Invalid selection", "Message", "GetTrusteesCount",
			"Identity", f.O, "Selection", "x");
		h.exchange("Missing Identity", "Message", "GetTrusteesCount");
		assertGolden("GetTrusteesCount.txt");
	}

	@Test public void testGetProperty() {
		h.exchange("Own identity", "Message", "GetProperty",
			"Identity", f.O, "Property", "Freetalk.Version");
		h.exchange("Remote identity", "Message", "GetProperty",
			"Identity", f.S, "Property", "IntroductionPuzzleCount");
		h.exchange("Nonexistent property", "Message", "GetProperty",
			"Identity", f.O, "Property", "NoSuchProperty");
		h.exchange("Unknown identity", "Message", "GetProperty",
			"Identity", idOf(FcpFixture.REQUEST_UNKNOWN), "Property", "Sone.Version");
		h.exchange("Missing Property", "Message", "GetProperty", "Identity", f.O);
		assertGolden("GetProperty.txt");
	}

	// Dispatching and generic errors

	@Test public void testUnknownAndInvalidMessages() {
		h.exchange("Unknown message", "Message", "NoSuchMessage");
		// CURRENT BEHAVIOUR, looks like a bug: A message without "Message" field causes a
		// NullPointerException in handlePluginFCPMessage() which is returned as "InternalError"
		// (and logged as error) instead of a proper error about the missing field.
		h.exchange("Missing Message field", "Identity", f.O);
		h.exchange("Message names are case sensitive", "Message", "ping");

		// Reply messages are not handled, the handler returns null.
		FCPPluginMessage request = FCPPluginMessage.construct(FcpHarness.sfs("Message", "Ping"),
			null);
		FCPPluginMessage replyToUs = FCPPluginMessage.constructSuccessReply(request);
		replyToUs.params.putOverwrite("Message", "Ping");
		FCPPluginMessage reply = mWoT.getFCPInterface().handlePluginFCPMessage(null, replyToUs);
		assertNull(reply);
		h.appendExchange("A reply message (success=true) is ignored", replyToUs, reply);
		assertGolden("UnknownMessage.txt");
	}

	@Test public void testLegacyAPI() {
		h.exchangeLegacy("Ping", "Message", "Ping");
		h.exchangeLegacy("GetIdentity", "Message", "GetIdentity", "Identity", f.S,
			"Truster", f.O);
		h.exchangeLegacy("Error", "Message", "GetIdentity",
			"Identity", idOf(FcpFixture.REQUEST_UNKNOWN));
		h.exchangeLegacy("Subscribe is not supported", "Message", "Subscribe",
			"To", "Identities");
		assertGolden("LegacyAPI.txt");
	}

	/** The "*.DeprecatedField" markers which are added if the class FCPInterface logs at level
	 *  MINOR. */
	@Test public void testDeprecatedFieldMarkers() {
		FcpHarness.setLogMINOR(true);
		h.exchange("GetIdentity", "Message", "GetIdentity", "Identity", f.S, "Truster", f.O);
		h.setMaskedKeyPattern(MIXED_IDENTITY_FIELDS); // See testGetIdentitiesByScore()
		h.exchange("GetIdentitiesByScore", "Message", "GetIdentitiesByScore",
			"Selection", "+", "Context", "Sone", "WantTrustValues", "true");
		h.setMaskedKeyPattern(null);
		h.exchange("GetIdentities", "Message", "GetIdentities", "Context", "Sone");
		h.exchange("Error", "Message", "NoSuchMessage");
		assertGolden("DeprecatedFieldMarkers.txt");
	}

	// Messages which modify the database

	@Test public void testCreateIdentity() throws Exception {
		h.exchange("With InsertURI, publishes trust list and puzzles", "Message",
			"CreateIdentity", "Nickname", "Bob", "Context", "Freetalk",
			"PublishTrustList", "true", "PublishIntroductionPuzzles", "true",
			"InsertURI", Keys.INSERT_B);
		h.exchange("With InsertURI as SSK, PublishTrustList=yes", "Message", "CreateIdentity",
			"Nickname", "Eve", "Context", "Sone", "PublishTrustList", "yes",
			"InsertURI", Keys.INSERT_E);
		assertGoldenWithDump("CreateIdentity.txt");
	}

	// CreateIdentity without InsertURI is not covered: It generates a random key with the
	// HighLevelSimpleClient of the node, which does not exist in unit tests.

	@Test public void testCreateIdentityErrors() throws Exception {
		h.exchange("InsertURI of an existing own identity", "Message", "CreateIdentity",
			"Nickname", "Owner2", "Context", "Freetalk", "PublishTrustList", "true",
			"InsertURI", Keys.INSERT_O);
		h.exchange("Invalid nickname", "Message", "CreateIdentity",
			"Nickname", "", "Context", "Freetalk", "PublishTrustList", "true",
			"InsertURI", Keys.INSERT_E);
		h.exchange("Invalid InsertURI", "Message", "CreateIdentity",
			"Nickname", "Eve", "Context", "Freetalk", "PublishTrustList", "true",
			"InsertURI", "abc");
		h.exchange("Request URI as InsertURI", "Message", "CreateIdentity",
			"Nickname", "Eve", "Context", "Freetalk", "PublishTrustList", "true",
			"InsertURI", Keys.REQUEST_E);
		h.exchange("Missing PublishTrustList", "Message", "CreateIdentity",
			"Nickname", "Eve", "Context", "Freetalk", "InsertURI", Keys.INSERT_E);
		h.exchange("Missing Context", "Message", "CreateIdentity",
			"Nickname", "Eve", "PublishTrustList", "true", "InsertURI", Keys.INSERT_E);
		h.exchange("Add B as remote identity", "Message", "AddIdentity",
			"RequestURI", Keys.REQUEST_B);
		h.exchange("InsertURI of an existing remote identity", "Message", "CreateIdentity",
			"Nickname", "Bob", "Context", "Freetalk", "PublishTrustList", "true",
			"InsertURI", Keys.INSERT_B);
		// CURRENT BEHAVIOUR, looks like a bug: The identity is created and stays in the
		// database even though an error is returned, because handleCreateIdentity() creates it
		// before setPublishIntroductionPuzzles() refuses puzzles without a trust list.
		h.exchange("Puzzles without trust list", "Message", "CreateIdentity",
			"Nickname", "Eve", "Context", "Freetalk", "PublishTrustList", "false",
			"PublishIntroductionPuzzles", "true", "InsertURI", Keys.INSERT_E);
		assertGoldenWithDump("CreateIdentity-errors.txt");
	}

	@Test public void testSetTrust() {
		h.exchange("New trust", "Message", "SetTrust",
			"Truster", f.O, "Trustee", f.N, "Value", "10", "Comment", "B is new");
		h.exchange("Change value and comment", "Message", "SetTrust",
			"Truster", f.O, "Trustee", f.S, "Value", "-5", "Comment", "S became bad");
		h.exchange("New trust from the other own identity, empty comment", "Message", "SetTrust",
			"Truster", f.A, "Trustee", f.M2, "Value", "100", "Comment", "");
		h.exchange("Value with leading +", "Message", "SetTrust",
			"Truster", f.A, "Trustee", f.M3, "Value", "+7", "Comment", "plus");
		h.exchange("Trust an own identity", "Message", "SetTrust",
			"Truster", f.O, "Trustee", f.A, "Value", "100", "Comment", "Alice");
		assertGoldenWithDump("SetTrust.txt");
	}

	@Test public void testSetTrustErrors() {
		h.exchange("Value out of range", "Message", "SetTrust",
			"Truster", f.O, "Trustee", f.N, "Value", "101", "Comment", "");
		h.exchange("Value out of byte range", "Message", "SetTrust",
			"Truster", f.O, "Trustee", f.N, "Value", "300", "Comment", "");
		h.exchange("Value not a number", "Message", "SetTrust",
			"Truster", f.O, "Trustee", f.N, "Value", "abc", "Comment", "");
		h.exchange("Truster is not an own identity", "Message", "SetTrust",
			"Truster", f.S, "Trustee", f.N, "Value", "1", "Comment", "");
		h.exchange("Unknown trustee", "Message", "SetTrust",
			"Truster", f.O, "Trustee", idOf(FcpFixture.REQUEST_UNKNOWN), "Value", "1",
			"Comment", "");
		h.exchange("Trust itself", "Message", "SetTrust",
			"Truster", f.O, "Trustee", f.O, "Value", "1", "Comment", "");
		h.exchange("Missing Comment", "Message", "SetTrust",
			"Truster", f.O, "Trustee", f.N, "Value", "1");
		h.exchange("Comment too long", "Message", "SetTrust",
			"Truster", f.O, "Trustee", f.N, "Value", "1", "Comment", repeat('x', 257));
		assertGoldenWithDump("SetTrust-errors.txt");
	}

	@Test public void testRemoveTrust() {
		h.exchange("Remove a trust", "Message", "RemoveTrust", "Truster", f.O, "Trustee", f.S);
		h.exchange("Remove a negative trust", "Message", "RemoveTrust",
			"Truster", f.O, "Trustee", f.M1);
		h.exchange("Nonexistent trust", "Message", "RemoveTrust",
			"Truster", f.O, "Trustee", f.N);
		h.exchange("Truster is not an own identity", "Message", "RemoveTrust",
			"Truster", f.S, "Trustee", f.M2);
		h.exchange("Missing Trustee", "Message", "RemoveTrust", "Truster", f.O);
		assertGoldenWithDump("RemoveTrust.txt");
	}

	@Test public void testAddIdentity() throws Exception {
		h.exchange("New identity", "Message", "AddIdentity",
			"RequestURI", FcpFixture.REQUEST_UNKNOWN);
		h.exchange("Existing fetched identity", "Message", "AddIdentity",
			"RequestURI", Keys.REQUEST_S);
		h.exchange("Own identity", "Message", "AddIdentity", "RequestURI", Keys.REQUEST_O);
		h.exchange("Invalid URI", "Message", "AddIdentity", "RequestURI", "abc");
		h.exchange("Insert URI", "Message", "AddIdentity", "RequestURI", Keys.INSERT_B);
		h.exchange("Missing RequestURI", "Message", "AddIdentity");
		assertGoldenWithDump("AddIdentity.txt");
	}

	@Test public void testContexts() {
		h.exchange("AddContext", "Message", "AddContext", "Identity", f.A, "Context", "Freemail");
		h.exchange("AddContext existing", "Message", "AddContext",
			"Identity", f.A, "Context", "Sone");
		h.exchange("AddContext to a remote identity", "Message", "AddContext",
			"Identity", f.S, "Context", "Freemail");
		h.exchange("AddContext invalid", "Message", "AddContext", "Identity", f.A, "Context", "");
		h.exchange("AddContext missing Context", "Message", "AddContext", "Identity", f.A);
		h.exchange("RemoveContext", "Message", "RemoveContext",
			"Identity", f.O, "Context", "Freetalk");
		h.exchange("RemoveContext nonexistent", "Message", "RemoveContext",
			"Identity", f.O, "Context", "NoSuchContext");
		h.exchange("RemoveContext of a remote identity", "Message", "RemoveContext",
			"Identity", f.S, "Context", "Freetalk");
		h.exchange("GetOwnIdentities afterwards", "Message", "GetOwnIdentities");
		assertGoldenWithDump("AddContext-RemoveContext.txt");
	}

	@Test public void testProperties() {
		h.exchange("SetProperty new", "Message", "SetProperty",
			"Identity", f.A, "Property", "Freemail.Version", "Value", "3");
		h.exchange("SetProperty overwrite", "Message", "SetProperty",
			"Identity", f.A, "Property", "Sone.Version", "Value", "0.9.9");
		h.exchange("SetProperty empty value", "Message", "SetProperty",
			"Identity", f.A, "Property", "Empty", "Value", "");
		h.exchange("SetProperty on a remote identity", "Message", "SetProperty",
			"Identity", f.S, "Property", "X", "Value", "Y");
		h.exchange("SetProperty missing Value", "Message", "SetProperty",
			"Identity", f.A, "Property", "X");
		h.exchange("GetProperty afterwards", "Message", "GetProperty",
			"Identity", f.A, "Property", "Sone.Version");
		h.exchange("RemoveProperty", "Message", "RemoveProperty",
			"Identity", f.O, "Property", "Freetalk.Version");
		h.exchange("RemoveProperty nonexistent", "Message", "RemoveProperty",
			"Identity", f.O, "Property", "NoSuchProperty");
		h.exchange("RemoveProperty of a remote identity", "Message", "RemoveProperty",
			"Identity", f.S, "Property", "Freetalk.Version");
		h.exchange("GetIdentity afterwards", "Message", "GetIdentity", "Identity", f.A);
		assertGoldenWithDump("SetProperty-GetProperty-RemoveProperty.txt");
	}

	// Introduction puzzles

	@Test public void testIntroductionPuzzles() throws Exception {
		f.addPuzzles(mWoT);
		FcpFixture.installIntroductionClient(mWoT);

		// O: S trusts O already, so only puzzles of C. One puzzle per inserter.
		h.exchange("GetIntroductionPuzzles for O", "Message", "GetIntroductionPuzzles",
			"Identity", f.O, "Type", "Captcha", "Amount", "10");
		// A: C has a negative score, so only the puzzle of S.
		h.exchange("GetIntroductionPuzzles for A", "Message", "GetIntroductionPuzzles",
			"Identity", f.A, "Type", "Captcha", "Amount", "10");
		// CURRENT BEHAVIOUR, looks like a bug: Amount 0 returns puzzles because
		// IntroductionClient.getPuzzles() only stops when result.size() == count after adding.
		h.exchange("GetIntroductionPuzzles Amount 0", "Message", "GetIntroductionPuzzles",
			"Identity", f.O, "Type", "Captcha", "Amount", "0");
		h.exchange("GetIntroductionPuzzles unknown type", "Message", "GetIntroductionPuzzles",
			"Identity", f.O, "Type", "NoSuchType", "Amount", "1");
		h.exchange("GetIntroductionPuzzles not an own identity", "Message",
			"GetIntroductionPuzzles", "Identity", f.S, "Type", "Captcha", "Amount", "1");
		h.exchange("GetIntroductionPuzzles invalid Amount", "Message", "GetIntroductionPuzzles",
			"Identity", f.O, "Type", "Captcha", "Amount", "x");

		h.exchange("GetIntroductionPuzzle", "Message", "GetIntroductionPuzzle",
			"Puzzle", f.P2);
		h.exchange("GetIntroductionPuzzle unknown", "Message", "GetIntroductionPuzzle",
			"Puzzle", "00000000-0000-0000-0000-00000000000f@" + f.S);

		h.exchange("SolveIntroductionPuzzle", "Message", "SolveIntroductionPuzzle",
			"Identity", f.O, "Puzzle", f.P2, "Solution", "abcde");
		h.exchange("SolveIntroductionPuzzle unknown puzzle", "Message",
			"SolveIntroductionPuzzle", "Identity", f.O,
			"Puzzle", "00000000-0000-0000-0000-00000000000f@" + f.S, "Solution", "abcde");
		h.exchange("SolveIntroductionPuzzle not an own identity", "Message",
			"SolveIntroductionPuzzle", "Identity", f.S, "Puzzle", f.P1, "Solution", "abcde");
		h.exchange("SolveIntroductionPuzzle missing Solution", "Message",
			"SolveIntroductionPuzzle", "Identity", f.O, "Puzzle", f.P1);
		h.exchange("GetIntroductionPuzzles for O after solving", "Message",
			"GetIntroductionPuzzles", "Identity", f.O, "Type", "Captcha", "Amount", "10");

		h.append(FcpFixture.dumpPuzzles(mWoT));
		assertGoldenWithDump("IntroductionPuzzles.txt");
	}

	// Subscriptions

	@Test public void testSubscribeUnsubscribe() throws Exception {
		FCPPluginConnection connection = FcpHarness.newConnection(FcpHarness.CONNECTION_ID);
		FCPPluginMessage identities = h.exchange("Subscribe to Identities", connection,
			FcpHarness.sfs("Message", "Subscribe", "To", "Identities"));
		h.addReplacement(identities.params.get("SubscriptionID"), "<SubscriptionID 1>");
		FCPPluginMessage trusts = h.exchange("Subscribe to Trusts", connection,
			FcpHarness.sfs("Message", "Subscribe", "To", "Trusts"));
		h.addReplacement(trusts.params.get("SubscriptionID"), "<SubscriptionID 2>");
		FCPPluginMessage scores = h.exchange("Subscribe to Scores", connection,
			FcpHarness.sfs("Message", "Subscribe", "To", "Scores"));
		h.addReplacement(scores.params.get("SubscriptionID"), "<SubscriptionID 3>");
		FCPPluginMessage again = h.exchange("Subscribe again", connection,
			FcpHarness.sfs("Message", "Subscribe", "To", "Trusts"));
		assertEquals(trusts.params.get("SubscriptionID"), again.params.get("SubscriptionID"));
		h.exchange("Invalid type", connection,
			FcpHarness.sfs("Message", "Subscribe", "To", "Puzzles"));
		h.exchange("Missing To", connection, FcpHarness.sfs("Message", "Subscribe"));

		h.exchange("Unsubscribe from Identities", null, FcpHarness.sfs("Message", "Unsubscribe",
			"SubscriptionID", identities.params.get("SubscriptionID")));
		h.exchange("Unsubscribe from Trusts", null, FcpHarness.sfs("Message", "Unsubscribe",
			"SubscriptionID", trusts.params.get("SubscriptionID")));
		h.exchange("Unsubscribe from Scores", null, FcpHarness.sfs("Message", "Unsubscribe",
			"SubscriptionID", scores.params.get("SubscriptionID")));
		h.exchange("Unsubscribe twice", null, FcpHarness.sfs("Message", "Unsubscribe",
			"SubscriptionID", scores.params.get("SubscriptionID")));
		h.exchange("Unsubscribe unknown", null, FcpHarness.sfs("Message", "Unsubscribe",
			"SubscriptionID", "00000000-0000-0000-0000-00000000000f"));
		h.exchange("Missing SubscriptionID", null, FcpHarness.sfs("Message", "Unsubscribe"));
		assertGolden("Subscribe-Unsubscribe.txt");

		assertNotNull(UUID.fromString(identities.params.get("SubscriptionID")));
	}

	// Helpers

	private static String idOf(String requestURI) {
		try {
			return IdentityID.constructAndValidateFromURI(
				new FreenetURI(requestURI)).toString();
		} catch(Exception e) {
			throw new RuntimeException(e);
		}
	}

	private String nameOf(String id) {
		if(id.equals(f.O)) return "O";
		if(id.equals(f.A)) return "A";
		if(id.equals(f.S)) return "S";
		if(id.equals(f.C)) return "C";
		if(id.equals(f.N)) return "N";
		return id;
	}

	private static String repeat(char c, int count) {
		StringBuilder s = new StringBuilder(count);
		for(int i = 0; i < count; ++i)
			s.append(c);
		return s.toString();
	}

}
