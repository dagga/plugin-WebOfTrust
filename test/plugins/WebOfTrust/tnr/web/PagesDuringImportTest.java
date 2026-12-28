/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.web;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractSingleNodeTest;
import plugins.WebOfTrust.database.SnapshotSource;
import plugins.WebOfTrust.tnr.fcp.FcpFixture;
import plugins.WebOfTrust.tnr.fcp.HeldImport;

/**
 * Which pages of the web interface are shown while an import is running, like
 * plugins.WebOfTrust.tnr.fcp.RequestsDuringImportTest for FCP. */
public final class PagesDuringImportTest extends AbstractSingleNodeTest {

	/** They never needed a lock which an import holds. */
	private static final Set<String> WITHOUT_LOCK = Set.of("CreateOwnIdentity", "GetPuzzle");

	private FcpFixture f;

	private WebHarness h;

	private WebHarness mNotLoggedIn;

	@Before public void setUpPages() throws Exception {
		f = FcpFixture.populate(mWebOfTrust);
		f.addPuzzles(mWebOfTrust);
		h = new WebHarness(mWebOfTrust);
		h.logIn(f.O);
		mNotLoggedIn = new WebHarness(h);
	}

	@After public void tearDownPages() {
		h.close();
	}

	@Test public void testPages() throws Exception {
		Map<String, Callable<String>> pages = new LinkedHashMap<String, Callable<String>>();
		pages.put("LogIn", () -> mNotLoggedIn.get("LogIn"));
		pages.put("MyIdentity", () -> h.get("MyIdentity"));
		pages.put("KnownIdentities", () -> h.get("KnownIdentities"));
		pages.put("KnownIdentities by score",
			() -> h.post("KnownIdentities", "sortby", "Score", "sorttype", "Descending"));
		pages.put("ShowIdentity", () -> h.get("ShowIdentity", "id", f.S));
		pages.put("CreateOwnIdentity", () -> h.get("CreateOwnIdentity"));
		pages.put("EditOwnIdentity", () -> h.get("EditOwnIdentity"));
		pages.put("DeleteOwnIdentity", () -> h.get("DeleteOwnIdentity"));
		pages.put("IntroduceIdentity", () -> h.get("IntroduceIdentity"));
		pages.put("GetPuzzle", () -> h.get("GetPuzzle", "PuzzleID", f.P1));
		pages.put("Login of an own identity", () -> new WebHarness(h).post("LogIn",
			"OwnIdentityID", f.A, "redirect-target", "/"));

		Map<String, String> before = getAll(pages);
		Map<String, String> waited;
		boolean hasSnapshots = mWebOfTrust.getDatabase() instanceof SnapshotSource;
		try(HeldImport heldImport = new HeldImport(mWebOfTrust)) {
			for(Map.Entry<String, Callable<String>> page : pages.entrySet()) {
				String title = page.getKey();
				assertTrue(title, !before.get(title).startsWith("RedirectException"));
				if(hasSnapshots || WITHOUT_LOCK.contains(title)) {
					assertEquals(title, before.get(title),
						heldImport.assertAnswered(title, page.getValue()));
				} else {
					heldImport.assertWaits(title, page.getValue());
				}
			}
			// It also shows statistics about the work in memory.
			heldImport.assertWaits("Statistics", () -> h.get("Statistics"));
			// Changes
			heldImport.assertWaits("SetTrust", () -> h.post("ShowIdentity",
				new String[] { "id", f.N }, "SetTrust", "true", "Value", "33", "Comment", "Late"));
			waited = heldImport.finish();
		}
		String changed = waited.get("SetTrust");
		assertTrue(changed, changed.contains("value=\"33\""));
		assertTrue("The trust of S was imported before", changed.contains(f.S));

		Map<String, String> after = getAll(pages);
		for(String title : new String[] { "KnownIdentities", "KnownIdentities by score",
				"ShowIdentity" })
			assertNotEquals(title, before.get(title), after.get(title));
	}

	private static Map<String, String> getAll(Map<String, Callable<String>> pages)
			throws Exception {

		Map<String, String> result = new LinkedHashMap<String, String>();
		for(Map.Entry<String, Callable<String>> page : pages.entrySet())
			result.put(page.getKey(), page.getValue().call());
		return result;
	}

}
