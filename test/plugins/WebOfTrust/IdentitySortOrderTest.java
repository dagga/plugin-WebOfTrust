/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.WebOfTrustQueries.SortOrder;

/**
 * Tests the order in which {@link WebOfTrust#getAllIdentitiesFilteredAndSorted(OwnIdentity, String,
 * SortOrder)} returns the identities if it sorts by edition.
 *
 * Many identities have the same edition, e.g. all which were not fetched yet. The web interface
 * shows the list in pages and does a new query for each page, so the order of those must be the same
 * at each query, and it must not change with a new version of WoT.
 * The expected orders were obtained with the function sortBy() of db4o, which was used before. */
public final class IdentitySortOrderTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	/** In the order in which the database returns them without sorting. */
	private List<Identity> mIdentities;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		addRandomIdentities(15);

		synchronized(mWoT) {
			mIdentities = new ArrayList<Identity>();
			for(Identity i : mWoT.getAllIdentities())
				mIdentities.add(i);
		}
		assertEquals(15, mIdentities.size());
	}

	/** Sets the edition of the identity at each index of {@link #mIdentities}. */
	private void setEditions(int... editions) {
		assertEquals(mIdentities.size(), editions.length);
		for(int i = 0; i < editions.length; ++i) {
			Identity identity = mIdentities.get(i);
			identity.forceSetEdition(editions[i]);
			identity.forceSetCurrentEditionFetchState(Identity.FetchState.Fetched);
			identity.storeAndCommit();
			assertEquals(editions[i], identity.getLastFetchedEdition());
		}
	}

	/** @return The indices in {@link #mIdentities} of the result of the query. */
	private String getOrder(String nickFilter, SortOrder order) {
		List<Integer> result = new ArrayList<Integer>();
		synchronized(mWoT) {
			for(Identity i : mWoT.getAllIdentitiesFilteredAndSorted(null, nickFilter, order))
				result.add(mIdentities.indexOf(i));
		}
		return result.toString();
	}

	@Test public void testDifferentEditions() {
		setEditions(5, 14, 2, 9, 11, 0, 7, 3, 13, 1, 12, 4, 10, 8, 6);
		assertEquals("[5, 9, 2, 7, 11, 0, 14, 6, 13, 3, 12, 4, 10, 8, 1]",
			getOrder(null, SortOrder.ByEditionAscending));
		assertEquals("[1, 8, 10, 4, 12, 3, 13, 6, 14, 0, 11, 7, 2, 9, 5]",
			getOrder(null, SortOrder.ByEditionDescending));
	}

	@Test public void testEqualEditions() {
		setEditions(1, 0, 2, 0, 1, 2, 2, 0, 1, 0, 0, 2, 1, 1, 0);
		assertEquals("[14, 7, 1, 10, 3, 9, 0, 12, 13, 8, 4, 6, 11, 2, 5]",
			getOrder(null, SortOrder.ByEditionAscending));
		assertEquals("[5, 11, 6, 2, 8, 4, 12, 13, 0, 14, 9, 10, 7, 3, 1]",
			getOrder(null, SortOrder.ByEditionDescending));
	}

	@Test public void testAllEditionsAreEqual() {
		setEditions(new int[15]);
		assertEquals("[14, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13]",
			getOrder(null, SortOrder.ByEditionAscending));
		assertEquals("[14, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13]",
			getOrder(null, SortOrder.ByEditionDescending));
	}

	/** The identities which the filter excludes must not influence the order. */
	@Test public void testNickFilter() throws Exception {
		for(int i = 0; i < mIdentities.size(); ++i)
			mIdentities.get(i).setNickname(i % 3 != 0 ? "Alice" + i : "Bob" + i);
		setEditions(1, 0, 2, 0, 1, 2, 2, 0, 1, 0, 0, 2, 1, 1, 0);
		assertEquals("[14, 1, 10, 7, 4, 13, 8, 2, 11, 5]",
			getOrder("aLICe", SortOrder.ByEditionAscending));
		assertEquals("[5, 11, 2, 8, 4, 13, 14, 10, 7, 1]",
			getOrder(" alice ", SortOrder.ByEditionDescending));
		assertEquals("[]", getOrder("Carol", SortOrder.ByEditionAscending));
	}
}
