/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.fcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.database.SnapshotSource;
import plugins.WebOfTrust.tnr.GoldenFiles;
import plugins.WebOfTrust.tnr.Keys;
import plugins.WebOfTrust.ui.fcp.FCPInterface;

/**
 * Which FCP messages are answered while an import is running: With a database which has snapshots,
 * all which only read. With db4o, only those which do not need the lock of WoT.
 * The answer is the one before the import, as it was not committed yet. */
public final class RequestsDuringImportTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	private FcpFixture f;

	/** Key = title. Messages which only read. */
	private final Map<String, String[]> mReads = new LinkedHashMap<String, String[]>();

	/** Messages which change something, so they have to wait for the import. */
	private final Map<String, String[]> mChanges = new LinkedHashMap<String, String[]>();

	/** Those of {@link #mReads} which the import does not affect. */
	private static final Set<String> UNAFFECTED = Set.of("Ping", "GetOwnIdentities",
		"GetIntroductionPuzzle", "GetIntroductionPuzzles", "GetTrusteesCount of O");

	/** Those of {@link #mReads} which never needed the lock which an import holds. */
	private static final Set<String> WITHOUT_LOCK = Set.of("Ping", "GetIntroductionPuzzle");

	/** Changes the state of a client instead of the one of WoT, thus is tested on its own. And the
	 *  one whose reply is random. */
	private static final Set<String> OTHER_MESSAGES
		= Set.of("Subscribe", "Unsubscribe", "RandomName");

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		f = FcpFixture.populate(mWoT);
		f.addPuzzles(mWoT);
		FcpFixture.installIntroductionClient(mWoT);

		read("Ping");
		read("GetTrust", "Truster", f.S, "Trustee", f.C);
		read("GetScore", "Truster", f.O, "Trustee", f.N);
		read("GetIdentity", "Identity", f.N, "Truster", f.O);
		read("GetOwnIdentities");
		read("GetIdentities");
		read("GetTrusts");
		read("GetScores");
		read("GetIdentitiesByScore", "Truster", f.O, "Selection", "+", "Context", "",
			"WantTrustValues", "true");
		mReads.put("GetIdentitiesByScore of all", new String[] { "Message",
			"GetIdentitiesByScore", "Selection", "+", "Context", "" });
		read("GetTrusters", "Identity", f.C, "Context", "");
		read("GetTrustersCount", "Identity", f.N);
		mReads.put("GetTrustersCount with selection", new String[] { "Message",
			"GetTrustersCount", "Identity", f.N, "Selection", "+" });
		read("GetTrustees", "Identity", f.S, "Context", "");
		read("GetTrusteesCount", "Identity", f.S);
		mReads.put("GetTrusteesCount with selection", new String[] { "Message",
			"GetTrusteesCount", "Identity", f.S, "Selection", "+" });
		mReads.put("GetTrusteesCount of O", new String[] { "Message", "GetTrusteesCount",
			"Identity", f.O });
		read("GetProperty", "Identity", f.S, "Property", "Freetalk.Version");
		read("GetIntroductionPuzzles", "Identity", f.O, "Type", "Captcha", "Amount", "5");
		read("GetIntroductionPuzzle", "Puzzle", f.P1);

		change("CreateIdentity", "Nickname", "New", "PublishTrustList", "true",
			"PublishIntroductionPuzzles", "false", "Context", "Test", "InsertURI", Keys.INSERT_B);
		change("SetTrust", "Truster", f.O, "Trustee", f.N, "Value", "1", "Comment", "");
		change("RemoveTrust", "Truster", f.O, "Trustee", f.C);
		change("AddIdentity", "RequestURI", FcpFixture.REQUEST_UNKNOWN);
		change("AddContext", "Identity", f.O, "Context", "Added");
		change("RemoveContext", "Identity", f.A, "Context", "Sone");
		change("SetProperty", "Identity", f.O, "Property", "P", "Value", "1");
		change("RemoveProperty", "Identity", f.A, "Property", "Sone.Version");
		change("SolveIntroductionPuzzle", "Identity", f.O, "Puzzle", f.P2, "Solution", "abc");
	}

	@After public void tearDown() throws Exception {
		FcpFixture.uninstallIntroductionClient(mWoT);
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private void read(String message, String... params) {
		mReads.put(message, message(message, params));
	}

	private void change(String message, String... params) {
		mChanges.put(message, message(message, params));
	}

	private static String[] message(String message, String[] params) {
		String[] result = new String[params.length + 2];
		result[0] = "Message";
		result[1] = message;
		System.arraycopy(params, 0, result, 2, params.length);
		return result;
	}

	private String request(String[] message) {
		FcpHarness harness = new FcpHarness(mWoT);
		String reply = harness.exchange("", message).params.get("Message");
		assertNotEquals(harness.getTranscript(), "Error", reply);
		return harness.getTranscript();
	}

	private Map<String, String> readAll() {
		Map<String, String> result = new TreeMap<String, String>();
		for(Map.Entry<String, String[]> read : mReads.entrySet())
			result.put(read.getKey(), request(read.getValue()));
		return result;
	}

	/** So nobody forgets to decide what a new message does. */
	@Test public void testAllMessagesAreTested() {
		File source = new File(GoldenFiles.getFixturesDirectory(),
			"../../src/" + FCPInterface.class.getName().replace('.', '/') + ".java");
		Set<String> expected = new TreeSet<String>();
		Matcher message = Pattern.compile("\\bmessage\\.equals\\(\"(\\w+)\"\\)")
			.matcher(GoldenFiles.read(source));
		while(message.find())
			expected.add(message.group(1));
		assertEquals(28, expected.size());

		Set<String> tested = new TreeSet<String>(OTHER_MESSAGES);
		for(String[] read : mReads.values())
			tested.add(read[1]);
		tested.addAll(mChanges.keySet());
		assertEquals(expected, tested);
	}

	@Test public void testReads() throws Exception {
		boolean hasSnapshots = mWoT.getDatabase() instanceof SnapshotSource;
		Map<String, String> before = readAll();
		Map<String, String> waited;

		try(HeldImport heldImport = new HeldImport(mWoT)) {
			for(Map.Entry<String, String[]> read : mReads.entrySet()) {
				String title = read.getKey();
				if(hasSnapshots || WITHOUT_LOCK.contains(title)) {
					assertEquals(title, before.get(title),
						heldImport.assertAnswered(title, () -> request(read.getValue())));
				} else {
					heldImport.assertWaits(title, () -> request(read.getValue()));
				}
			}
			waited = heldImport.finish();
		}

		Map<String, String> after = readAll();
		for(String title : mReads.keySet()) {
			assertEquals(title, UNAFFECTED.contains(title),
				before.get(title).equals(after.get(title)));
			if(waited.containsKey(title))
				assertEquals(title, after.get(title), waited.get(title));
		}
	}

	@Test public void testChanges() throws Exception {
		try(HeldImport heldImport = new HeldImport(mWoT)) {
			for(Map.Entry<String, String[]> change : mChanges.entrySet())
				heldImport.assertWaits(change.getKey(), () -> request(change.getValue()));
			assertEquals(mChanges.keySet(), heldImport.finish().keySet());
		}
	}

	/** Subscribe sends the existing objects in the order of the changes, so it has to wait. */
	@Test public void testSubscribe() throws Exception {
		CapturingFcpClient client = new CapturingFcpClient(FcpHarness.CONNECTION_ID);
		client.install(mWoT);
		try(HeldImport heldImport = new HeldImport(mWoT)) {
			List<String> types = List.of("Identities", "Trusts", "Scores");
			for(String type : types) {
				heldImport.assertWaits(type, () -> new FcpHarness(mWoT).exchange("",
					client.getConnection(), FcpHarness.sfs("Message", "Subscribe", "To", type))
					.params.get("Message"));
			}
			assertEquals(Map.of("Identities", "Subscribed", "Trusts", "Subscribed", "Scores",
				"Subscribed"), heldImport.finish());
		}
	}

}
