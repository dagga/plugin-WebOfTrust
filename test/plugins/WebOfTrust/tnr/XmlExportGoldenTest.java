/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Before;
import org.junit.Test;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.XMLTransformer;

/**
 * Non-regression test (TNR) of the identity XML format produced by
 * {@link XMLTransformer#exportOwnIdentity(OwnIdentity, java.io.OutputStream)}, which is what
 * other WoT nodes on the network parse. Plan section T1.1.
 *
 * The golden files are canonicalised with {@link XmlSupport#canonicalize(String)}: no
 * indentation, build number masked, trust list sorted.
 *
 * Differences on the IdentityFetcher rewrite branch: see
 * test/fixtures/xml/EXPECTED-DIFFERENCES-rewrite.md. Its output of
 * {@link #testExportOwnIdentity()} is pinned in export-own-identity.rewrite.xml, and must equal
 * the fixture import/o-exported-by-rewrite.xml which {@link XmlCrossVersionCompatTest} imports
 * into "next". */
public final class XmlExportGoldenTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	@Before public void setUp() {
		mWoT = constructEmptyWebOfTrust();
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private OwnIdentity createOwnIdentity(boolean publishTrustList) throws Exception {
		OwnIdentity o = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "TNROwn",
			publishTrustList, "TNR");
		mWoT.addContext(o.getID(), "Freetalk");
		mWoT.setProperty(o.getID(), "TNR.Plain", "value");
		mWoT.setProperty(o.getID(), "TNR.Escaped", "a \"quoted\" <b> & 'c' é");
		return mWoT.getOwnIdentityByID(o.getID());
	}

	/**
	 * Own identity O trusting identities in the four edition states which matter for the
	 * exported edition (see the plan, T1.1):
	 * - S: never fetched: raw edition 0, NotFetched.
	 * - C: fetched at 5: raw edition 5, Fetched.
	 * - M1: raw edition 7, NotFetched (e.g. after markForRefetch() or a hint-driven increase).
	 * - M2: raw edition 3, ParsingFailed.
	 * - A: never fetched but with an edition hint of 10: the hint is NOT exported.
	 * Also pins the escaping of comments, contexts and properties. */
	@Test public void testExportOwnIdentity() throws Exception {
		OwnIdentity o = createOwnIdentity(true);
		Identity s = mWoT.addIdentity(Keys.REQUEST_S);
		Identity c = mWoT.addIdentity(Keys.REQUEST_C);
		Identity m1 = mWoT.addIdentity(Keys.REQUEST_M1);
		Identity m2 = mWoT.addIdentity(Keys.REQUEST_M2);
		Identity a = mWoT.addIdentity(Keys.REQUEST_A);

		mWoT.setTrust(o.getID(), s.getID(), (byte)100, "never fetched");
		mWoT.setTrust(o.getID(), c.getID(), (byte)50, "fetched at 5");
		mWoT.setTrust(o.getID(), m1.getID(), (byte)0, "raw edition 7, not fetched");
		mWoT.setTrust(o.getID(), m2.getID(), (byte)-100, "parsing failed at 3");
		mWoT.setTrust(o.getID(), a.getID(), (byte)1, "hint 10; \"quotes\" & <tags> é");

		XmlSupport.forceEditionAndFetchState(mWoT, mWoT.getIdentityByID(c.getID()), 5,
			FetchState.Fetched);
		XmlSupport.forceEditionAndFetchState(mWoT, mWoT.getIdentityByID(m1.getID()), 7,
			FetchState.NotFetched);
		XmlSupport.forceEditionAndFetchState(mWoT, mWoT.getIdentityByID(m2.getID()), 3,
			FetchState.ParsingFailed);
		Identity aStored = mWoT.getIdentityByID(a.getID());
		aStored.forceSetNewEditionHint(10);
		XmlSupport.storeAndCommit(mWoT, aStored);

		assertEquals(5, Compat.getRawEdition(mWoT.getIdentityByID(c.getID())));
		assertEquals(10, mWoT.getIdentityByID(a.getID()).getLatestEditionHint());

		String raw = XmlSupport.exportOwnIdentity(mWoT, mWoT.getOwnIdentityByID(o.getID()));
		assertTrue(raw.contains("Version=\"" + plugins.WebOfTrust.Version.getRealVersion() + "\""));

		String canonical = XmlSupport.canonicalize(raw);
		GoldenFiles.assertMatches("xml/export-own-identity.next.xml", canonical);
		// XmlCrossVersionCompatTest imports this file into "next" as the export of the rewrite.
		assertEquals(XmlSupport.canonicalize(
			XmlSupport.readFixture("import/o-exported-by-rewrite.xml")), canonical);
	}

	/** publishTrustList == false: no TrustList element at all, even though trusts were given.
	 *  The "Introduction" context and puzzle count property are not added by createOwnIdentity()
	 *  then. */
	@Test public void testExportOwnIdentityWithoutTrustList() throws Exception {
		OwnIdentity o = createOwnIdentity(false);
		Identity s = mWoT.addIdentity(Keys.REQUEST_S);
		mWoT.setTrust(o.getID(), s.getID(), (byte)100, "not exported");
		assertEquals(1, mWoT.getGivenTrusts(mWoT.getOwnIdentityByID(o.getID())).size());

		String raw = XmlSupport.exportOwnIdentity(mWoT, mWoT.getOwnIdentityByID(o.getID()));
		assertFalse(raw.contains("<TrustList"));
		assertFalse(raw.contains("<Trust "));

		GoldenFiles.assertMatches("xml/export-own-identity-no-trustlist.next.xml",
			XmlSupport.canonicalize(raw));
	}

	/** An own identity which publishes a trust list but has given no trust: empty TrustList. */
	@Test public void testExportOwnIdentityWithEmptyTrustList() throws Exception {
		OwnIdentity o = createOwnIdentity(true);
		String raw = XmlSupport.exportOwnIdentity(mWoT, mWoT.getOwnIdentityByID(o.getID()));
		GoldenFiles.assertMatches("xml/export-own-identity-empty-trustlist.next.xml",
			XmlSupport.canonicalize(raw));
	}

	private static final Pattern TRUST_IDENTITY = Pattern.compile("<Trust [^>]*Identity=\"([^\"]+)\"");

	private static Set<String> exportedTrusteeIDs(String xml) throws Exception {
		Set<String> result = new HashSet<String>();
		Matcher m = TRUST_IDENTITY.matcher(xml);
		while(m.find()) {
			String uri = m.group(1);
			// The ID of an identity is its routing key in Base64.
			String id = freenet.support.Base64.encode(new FreenetURI(uri).getRoutingKey());
			assertTrue("Duplicate trustee in XML: " + uri, result.add(id));
		}
		return result;
	}

	/**
	 * At most {@link XMLTransformer#MAX_IDENTITY_XML_TRUSTEE_AMOUNT} (512) trust values are
	 * exported. Which ones is decided by sorting the trustees descending by their last-fetched
	 * date ({@code WebOfTrust.getGivenTrustsSortedDescendingByLastSeen()}): Here 512 trustees
	 * have been fetched (by importing an XML for each) and 2 never, so the 2 never fetched ones
	 * must be dropped, whatever their trust value. */
	@Test public void testMaxTrusteeAmount() throws Exception {
		assertEquals(512, XMLTransformer.MAX_IDENTITY_XML_TRUSTEE_AMOUNT);

		OwnIdentity o = createOwnIdentity(true);
		final int fetchedCount = XMLTransformer.MAX_IDENTITY_XML_TRUSTEE_AMOUNT;
		List<String> fetched = new ArrayList<String>();
		List<String> neverFetched = new ArrayList<String>();
		for(int i = 0; i < fetchedCount + 2; ++i) {
			String uri = XmlSupport.syntheticRequestURI(i);
			Identity trustee = mWoT.addIdentity(uri);
			// The never fetched ones get the highest trust to show that the value doesn't matter.
			boolean isFetched = i >= 2;
			mWoT.setTrust(o.getID(), trustee.getID(), (byte)(isFetched ? 1 : 100), "t" + i);
			(isFetched ? fetched : neverFetched).add(trustee.getID());
		}

		String minimalXML = XmlSupport.readFixture("import/minimal-no-trustlist.xml");
		for(int i = 2; i < fetchedCount + 2; ++i) {
			XmlSupport.importIdentity(mWoT,
				XmlSupport.uri(XmlSupport.syntheticRequestURI(i), 1), minimalXML);
		}
		for(String id : fetched)
			assertEquals(FetchState.Fetched, mWoT.getIdentityByID(id).getCurrentEditionFetchState());

		String raw = XmlSupport.exportOwnIdentity(mWoT, mWoT.getOwnIdentityByID(o.getID()));
		Set<String> exported = exportedTrusteeIDs(raw);
		assertEquals(XMLTransformer.MAX_IDENTITY_XML_TRUSTEE_AMOUNT, exported.size());
		assertEquals(new HashSet<String>(fetched), exported);
		for(String id : neverFetched)
			assertFalse(exported.contains(id));
		// Size limit of the network: Importing a file of this size must be allowed.
		assertTrue(raw.getBytes(XmlSupport.UTF8).length < XMLTransformer.MAX_IDENTITY_XML_BYTE_SIZE);
	}

}
