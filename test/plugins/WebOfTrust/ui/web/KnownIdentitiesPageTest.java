/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.ui.web;

import static org.junit.Assert.assertEquals;
import static plugins.WebOfTrust.ui.web.KnownIdentitiesPage.IDENTITIES_PER_PAGE;
import static plugins.WebOfTrust.ui.web.KnownIdentitiesPage.getExistingPage;
import static plugins.WebOfTrust.ui.web.KnownIdentitiesPage.getPageCount;

import org.junit.Test;

/** Tests the division of the list of {@link KnownIdentitiesPage} into pages. */
public final class KnownIdentitiesPageTest {

	@Test public void testGetPageCount() {
		assertEquals(1, getPageCount(0));
		assertEquals(1, getPageCount(1));
		assertEquals(1, getPageCount(IDENTITIES_PER_PAGE));
		assertEquals(2, getPageCount(IDENTITIES_PER_PAGE + 1));
		assertEquals(2, getPageCount(2 * IDENTITIES_PER_PAGE));
		assertEquals(3, getPageCount(2 * IDENTITIES_PER_PAGE + 1));
	}

	@Test public void testExistingPageIsKept() {
		assertEquals(0, getExistingPage(0, 0));
		assertEquals(0, getExistingPage(0, 1));
		assertEquals(1, getExistingPage(1, IDENTITIES_PER_PAGE + 1));
		assertEquals(2, getExistingPage(2, 3 * IDENTITIES_PER_PAGE));
	}

	@Test public void testTooHighPageIsReplacedByLastPage() {
		assertEquals(0, getExistingPage(1, 0));
		assertEquals(0, getExistingPage(1, IDENTITIES_PER_PAGE - 1));
		assertEquals(1, getExistingPage(2, IDENTITIES_PER_PAGE + 1));
		assertEquals(1, getExistingPage(7, 2 * IDENTITIES_PER_PAGE));
		assertEquals(1, getExistingPage(Integer.MAX_VALUE, 2 * IDENTITIES_PER_PAGE));
	}

	/** Not intended, but was always like that. */
	@Test public void testPageAfterFullLastPageIsEmpty() {
		assertEquals(1, getExistingPage(1, IDENTITIES_PER_PAGE));
		assertEquals(2, getExistingPage(2, 2 * IDENTITIES_PER_PAGE));
	}

}
