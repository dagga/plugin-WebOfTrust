/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static java.util.Arrays.asList;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.WebOfTrustQueries.SortOrder;
import freenet.keys.FreenetURI;

/**
 * Non-regression test (TNR) of {@link WebOfTrust#getAllIdentitiesFilteredAndSorted(OwnIdentity,
 * String, SortOrder)}, which the list of known identities on the web interface uses. The database
 * does the sorting and filtering, so the results depend on how it treats null, upper case, and
 * characters which are special in patterns.
 *
 * The order of identities which are equal with regards to the sorting is not specified, so only
 * the values by which they are sorted are compared there. */
public final class SortedIdentitiesTest extends AbstractJUnit4BaseTest {

	/** "Aerger" with an umlaut. */
	private static final String NON_ASCII_NICKNAME = "\u00c4rger";

	private WebOfTrust mWoT;

	private OwnIdentity mOwn;

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		mOwn = mWoT.createOwnIdentity(new FreenetURI(ScoreGraph.OWN.get("O1")), "Owner", false,
			null);
		// Has Scores and trusts as well, which must not be mixed up with the ones of mOwn.
		OwnIdentity other = mWoT.createOwnIdentity(new FreenetURI(ScoreGraph.OWN.get("O2")),
			"other", false, null);

		addFetched("A", "beta", 5, 20);
		addFetched("B", "Beta", 2, -7);
		addFetched("C", "alpha", 9, 20);
		addFetched("D", "ALPHABET", 1, 0);
		addFetched("E", "100%_sure", 5, 100);
		addFetched("F", NON_ASCII_NICKNAME, 3, -100);
		// Not fetched yet, so they have no nickname.
		mWoT.setTrust(mOwn.getID(), add("H").getID(), (byte)50, "");
		add("I");
		mWoT.setTrust(other.getID(), add("L1").getID(), (byte)1, "");
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private Identity add(String name) throws Exception {
		return mWoT.addIdentity(ScoreGraph.OTHERS.get(name));
	}

	private void addFetched(String name, String nickname, long edition, int trust)
			throws Exception {
		Identity identity = add(name);
		mWoT.setTrust(mOwn.getID(), identity.getID(), (byte)100, "");
		new IdentityXml(nickname, false).importAs(mWoT, ScoreGraph.OTHERS.get(name), edition);
		mWoT.setTrust(mOwn.getID(), identity.getID(), (byte)trust, "");
	}

	private List<Identity> query(String filter, SortOrder order) {
		List<String> ids = new ArrayList<String>();
		List<Identity> result = new ArrayList<Identity>();
		for(Identity i : mWoT.getAllIdentitiesFilteredAndSorted(mOwn, filter, order)) {
			ids.add(i.getID());
			result.add(i);
		}
		// The web interface repeats the query for each page.
		List<String> repeated = new ArrayList<String>();
		for(Identity i : mWoT.getAllIdentitiesFilteredAndSorted(mOwn, filter, order))
			repeated.add(i.getID());
		assertEquals(ids, repeated);
		return result;
	}

	private List<String> nicknames(String filter, SortOrder order) {
		List<String> result = new ArrayList<String>();
		for(Identity i : query(filter, order))
			result.add(i.getNickname());
		return result;
	}

	private static <T> List<T> reversed(List<T> list) {
		List<T> result = new ArrayList<T>(list);
		Collections.reverse(result);
		return result;
	}

	/** Upper case is sorted before lower case. Identities without a nickname are always last.
	 *  The position of nicknames with characters outside of ASCII is not checked: db4o compares
	 *  them by the lower byte of the character first, and as signed bytes, which makes no sense. */
	@Test public void testByNickname() {
		List<String> sorted = asList("100%_sure", "ALPHABET", "Beta", "Owner", "alpha", "beta",
			"other");
		List<String> none = asList(null, null, null);

		List<String> expected = new ArrayList<String>(sorted);
		expected.addAll(none);
		assertEquals(expected, asciiNicknames("", SortOrder.ByNicknameAscending));
		assertEquals(expected, asciiNicknames(null, SortOrder.ByNicknameAscending));

		expected = reversed(sorted);
		expected.addAll(none);
		assertEquals(expected, asciiNicknames("", SortOrder.ByNicknameDescending));
	}

	private List<String> asciiNicknames(String filter, SortOrder order) {
		List<String> result = nicknames(filter, order);
		assertTrue(result.remove(NON_ASCII_NICKNAME));
		return result;
	}

	/** Only the identities which have a Score of the own identity. */
	@Test public void testByScore() throws Exception {
		List<Integer> expected = asList(-100, -7, 0, 20, 20, 50, 100, Integer.MAX_VALUE);
		assertEquals(expected, scores(SortOrder.ByScoreAscending));
		assertEquals(reversed(expected), scores(SortOrder.ByScoreDescending));
	}

	private List<Integer> scores(SortOrder order) throws Exception {
		List<Integer> result = new ArrayList<Integer>();
		for(Identity i : query("", order))
			result.add(mWoT.getScore(mOwn, i).getScore());
		return result;
	}

	/** Only the identities which the own identity trusts or distrusts. */
	@Test public void testByLocalTrust() throws Exception {
		List<Integer> expected = asList(-100, -7, 0, 20, 20, 50, 100);
		assertEquals(expected, trusts(SortOrder.ByLocalTrustAscending));
		assertEquals(reversed(expected), trusts(SortOrder.ByLocalTrustDescending));
	}

	private List<Integer> trusts(SortOrder order) throws Exception {
		List<Integer> result = new ArrayList<Integer>();
		for(Identity i : query("", order)) {
			Trust trust = mWoT.getTrust(mOwn, i);
			result.add((int)trust.getValue());
		}
		return result;
	}

	@Test public void testByEdition() {
		// 3 were never fetched, 2 are own identities.
		List<Long> expected = asList(-1L, -1L, -1L, 0L, 0L, 1L, 2L, 3L, 5L, 5L, 9L);
		assertEquals(expected, editions(SortOrder.ByEditionAscending));
		assertEquals(reversed(expected), editions(SortOrder.ByEditionDescending));
	}

	private List<Long> editions(SortOrder order) {
		List<Long> result = new ArrayList<Long>();
		for(Identity i : query("", order))
			result.add(i.getLastFetchedEdition());
		return result;
	}

	/** The filter is a part of the nickname, regardless of upper and lower case. No character of it
	 *  is special. Identities without a nickname never match. */
	@Test public void testFilter() {
		SortOrder order = SortOrder.ByNicknameAscending;
		assertEquals(asList("ALPHABET", "Beta", "beta"), nicknames("bet", order));
		assertEquals(asList("ALPHABET", "Beta", "beta"), nicknames("  BeT ", order));
		assertEquals(asList("beta", "Beta", "ALPHABET"),
			nicknames("bet", SortOrder.ByNicknameDescending));
		assertEquals(asList(NON_ASCII_NICKNAME), nicknames("\u00e4R", order));
		assertEquals(asList("100%_sure"), nicknames("%", order));
		assertEquals(asList("100%_sure"), nicknames("_", order));
		assertEquals(asList(), nicknames("b%a", order));
		assertEquals(asList(), nicknames("b.t", order));
		assertEquals(asList(), nicknames("null", order));
	}

	/** The filter works with each way of sorting. */
	@Test public void testFilterAndSorting() {
		assertEquals(asList("Beta", "ALPHABET", "beta"),
			nicknames("bet", SortOrder.ByScoreAscending));
		assertEquals(asList("beta", "ALPHABET", "Beta"),
			nicknames("bet", SortOrder.ByScoreDescending));
		assertEquals(asList("Beta", "ALPHABET", "beta"),
			nicknames("bet", SortOrder.ByLocalTrustAscending));
		assertEquals(asList("beta", "ALPHABET", "Beta"),
			nicknames("bet", SortOrder.ByLocalTrustDescending));
		assertEquals(asList("ALPHABET", "Beta", "beta"),
			nicknames("bet", SortOrder.ByEditionAscending));
		assertEquals(asList("beta", "Beta", "ALPHABET"),
			nicknames("bet", SortOrder.ByEditionDescending));
		// "other" has no Score of the own identity.
		assertEquals(asList("Owner"), nicknames("er", SortOrder.ByScoreDescending).subList(0, 1));
		assertEquals(asList(), nicknames("other", SortOrder.ByScoreDescending));
	}

}
