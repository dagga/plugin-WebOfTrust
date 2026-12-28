/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.web;

import static org.junit.Assert.assertEquals;

import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractSingleNodeTest;
import plugins.WebOfTrust.tnr.CanonicalDump;
import plugins.WebOfTrust.tnr.GoldenFiles;
import plugins.WebOfTrust.tnr.fcp.FcpFixture;

/**
 * Non-regression test (TNR) of the web interface: Requests each page with the fixed database of
 * the {@link FcpFixture} and compares the HTML with golden files in test/fixtures/web/.
 * The format of the golden files is described at {@link WebHarness}. */
public final class WebPageGoldenTest extends AbstractSingleNodeTest {

	private FcpFixture f;

	private WebHarness h;

	private final StringBuilder mTranscript = new StringBuilder();

	@Before public void setUpPages() throws Exception {
		h = new WebHarness(mWebOfTrust);
	}

	@After public void tearDownPages() {
		h.close();
	}

	private void get(String title, String page, String... params) throws Exception {
		mTranscript.append("## ").append(title).append('\n').append(h.get(page, params));
	}

	private void post(String title, String page, String... parts) throws Exception {
		mTranscript.append("## ").append(title).append('\n').append(h.post(page, parts));
	}

	private void assertGolden(String file) {
		GoldenFiles.assertMatches("web/" + file, mTranscript.toString());
		mTranscript.setLength(0);
	}

	/** In a single test as each one needs a node of its own. */
	@Test public void testPages() throws Exception {
		get("Nobody is logged in", "MyIdentity");
		get("There is no own identity", "LogIn");
		get("Without identities", "Statistics");
		assertGolden("empty.txt");

		f = FcpFixture.populate(mWebOfTrust);
		f.addPuzzles(mWebOfTrust);

		get("Two own identities", "LogIn");
		get("With a target", "LogIn", "redirect-target", "/Sone/");
		post("Unknown identity", "LogIn", "OwnIdentityID", f.S, "redirect-target", "/Sone/");
		post("Log in", "LogIn", "OwnIdentityID", f.O, "redirect-target", "/Sone/?a=b");
		assertGolden("LogIn.txt");

		get("The logged in identity", "MyIdentity");
		get("Edit it", "EditOwnIdentity");
		get("Delete it", "DeleteOwnIdentity");
		get("Create another one", "CreateOwnIdentity");
		assertGolden("OwnIdentity.txt");

		get("Default order", "KnownIdentities");
		assertEquals(List.of("Alice", "Carol", "Seed"), h.getOrder());
		post("By score, highest first", "KnownIdentities", "sortby", "Score", "sorttype",
			"Descending");
		// Alice is missing as it has no Score, and thus was not in the result of the query.
		assertEquals(List.of("Seed", "Carol"), h.getOrder());
		post("Only some nicknames", "KnownIdentities", "nickfilter", "ar");
		post("Page which does not exist", "KnownIdentities", "page", "7");
		assertGolden("KnownIdentities.txt");

		get("The logged in identity", "ShowIdentity", "id", f.O);
		get("Remote identity", "ShowIdentity", "id", f.S);
		get("Distrusted by us", "ShowIdentity", "id", f.M1);
		get("Not downloaded yet", "ShowIdentity", "id", f.M2);
		assertGolden("ShowIdentity.txt");

		get("Puzzles", "IntroduceIdentity");
		get("Image which is none", "GetPuzzle", "PuzzleID", f.P1);
		get("Unknown puzzle", "GetPuzzle", "PuzzleID", "unknown");
		assertGolden("IntroduceIdentity.txt");

		get("With identities", "Statistics");
		assertGolden("Statistics.txt");
	}

	/** Each page which is shown after a change shows the state after it. */
	@Test public void testChanges() throws Exception {
		f = FcpFixture.populate(mWebOfTrust);
		f.addPuzzles(mWebOfTrust);
		h.logIn(f.O);

		mTranscript.append("## Trust N\n").append(h.post("ShowIdentity", new String[] { "id", f.N },
			"SetTrust", "true", "Value", "10", "Comment", "New"));
		mTranscript.append("## Invalid value\n").append(h.post("ShowIdentity",
			new String[] { "id", f.N }, "SetTrust", "true", "Value", "x", "Comment", ""));
		mTranscript.append("## Remove the trust\n").append(h.post("ShowIdentity",
			new String[] { "id", f.N }, "SetTrust", "true", "Value", "", "Comment", ""));
		post("Change two trusts", "KnownIdentities", "SetTrust", "true",
			"SetTrustOf" + f.S, f.S, "Value" + f.S, "90", "Comment" + f.S, "Changed",
			"SetTrustOf" + f.C, f.C, "Value" + f.C, "", "Comment" + f.C, "");
		post("Add an identity", "KnownIdentities", "AddIdentity", "true", "IdentityURI",
			FcpFixture.REQUEST_UNKNOWN, "SetTrust", "true", "SetTrustOf", "void", "Value", "20",
			"Comment", "Added");
		post("Edit", "EditOwnIdentity", "Edit", "true", "PublishTrustList", "false");
		post("Solve a puzzle", "IntroduceIdentity", "Solve", "true", "id0", f.P2,
			"Solution" + f.P2, "abc");
		post("Without password of the form", "EditOwnIdentity", "formPassword", "wrong");
		mTranscript.append("# CanonicalDump\n")
			.append(new CanonicalDump().dump(mWebOfTrust)).append('\n');
		post("Delete", "DeleteOwnIdentity", "confirm", "true");
		get("Logged out", "MyIdentity");
		assertGolden("changes.txt");
	}

}
