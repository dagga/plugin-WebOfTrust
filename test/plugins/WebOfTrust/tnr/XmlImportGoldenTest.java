/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.XMLTransformer;

/**
 * Non-regression test (TNR) of {@link XMLTransformer#importIdentity(freenet.keys.FreenetURI,
 * java.io.InputStream)}: imports the identity XML files of test/fixtures/xml/import/ into the
 * deterministic receiving WoT of {@link XmlReceiverBase} and compares the resulting database
 * dump with test/fixtures/xml/import-results/*.next.txt. Plan section T1.2.
 *
 * The rules of branch "next" which these tests pin (XMLTransformer.importIdentity()):
 * - Identities which shouldn't be fetched (no score >= 0 and no capacity > 0) are ignored.
 * - Editions older than the current raw edition are ignored.
 * - The same edition is ignored if it is Fetched, re-imported if it is NotFetched or
 *   ParsingFailed.
 * - Parse errors are thrown after the edition checks and mark the edition as ParsingFailed.
 * - Trust lists are imported for any publisher, but new identities are only created if the
 *   publisher has capacity > 0 and edition hints only accepted if its score is > 0.
 *
 * Differences on the IdentityFetcher rewrite branch, pinned in the import-results/*.rewrite.txt
 * files which override the *.next.txt ones there: see
 * test/fixtures/xml/EXPECTED-DIFFERENCES-rewrite.md. In short:
 * - Edition hints of trust lists don't change Identity.getLatestEditionHint() anymore, they are
 *   passed to the IdentityDownloaders.
 * - Editions &lt;= the last fetched edition are ignored, also if it is ParsingFailed, see
 *   {@link #testSameEditionIgnoredIfParsingFailed()}.
 * - A failed import is rolled back entirely, including the attributes of the identity which it
 *   had changed before importing the trust list. */
public final class XmlImportGoldenTest extends XmlReceiverBase {

	/** The receiving WoT before any import, the base of all other golden files. */
	@Test public void testReceiverBeforeImport() {
		assertGolden("receiver-initial");
	}

	/** Normal file (as exported by build0021, root Version="21") of A, who has capacity:
	 *  S known; C and M1 created with raw edition 0 and their edition as hint; M2, known without
	 *  score, receives the trust. A is at raw edition 1, Fetched, and its trusts have
	 *  trusterEdition 1.
	 *  The hints of the known S, O and M2 (3, 2, 1) are not stored in their latestEditionHint on
	 *  the rewrite, which passes them to the IdentityDownloaders ("next" stores them). */
	@Test public void testImportNormal() throws Exception {
		importFixture(Keys.REQUEST_A, 1, "a-v1.xml");
		assertEquals(FetchState.Fetched, identity(mA).getCurrentEditionFetchState());
		assertGolden("a-v1");
	}

	/** A newer edition replaces the trust list: trusts not in the new edition are removed,
	 *  the nickname cannot change, contexts and properties are replaced. */
	@Test public void testImportNewerEdition() throws Exception {
		importFixture(Keys.REQUEST_A, 1, "a-v1.xml");
		importFixture(Keys.REQUEST_A, 2, "a-v2-changed.xml");
		assertEquals("Alice", identity(mA).getNickname());
		assertGolden("a-v1-then-v2");
	}

	/** An edition older than the current one is ignored entirely. */
	@Test public void testOlderEditionIgnored() throws Exception {
		importFixture(Keys.REQUEST_A, 5, "a-v1.xml");
		String before = dump();
		importFixture(Keys.REQUEST_A, 4, "a-v2-changed.xml");
		assertEquals(before, dump());
		// Also when the older edition cannot be parsed: no ParsingFailed.
		importFixture(Keys.REQUEST_A, 3, "a-malformed.xml");
		assertEquals(before, dump());
		assertGolden("a-v1-at-5");
	}

	/** The same edition is ignored if it was fetched already. */
	@Test public void testSameEditionIgnoredIfFetched() throws Exception {
		importFixture(Keys.REQUEST_A, 5, "a-v1.xml");
		String before = dump();
		importFixture(Keys.REQUEST_A, 5, "a-v2-changed.xml");
		assertEquals(before, dump());
		assertGolden("a-v1-at-5");
	}

	/** The same edition is ignored if it was marked as ParsingFailed: the rewrite ignores every
	 *  edition &lt;= Identity.getLastFetchedEdition(), which includes ParsingFailed ones.
	 *  On "next" this test was testSameEditionReimportedIfParsingFailed(): the edition was
	 *  imported again and became Fetched (golden file a-v1-at-5.next.txt). */
	@Test public void testSameEditionIgnoredIfParsingFailed() throws Exception {
		importFixture(Keys.REQUEST_A, 5, "a-malformed.xml");
		assertEquals(FetchState.ParsingFailed, identity(mA).getCurrentEditionFetchState());
		assertEquals(5, Compat.getRawEdition(identity(mA)));
		String before = dump();
		importFixture(Keys.REQUEST_A, 5, "a-v1.xml");
		assertEquals(FetchState.ParsingFailed, identity(mA).getCurrentEditionFetchState());
		assertEquals(before, dump());
	}

	/** The same edition is imported if it is NotFetched, e.g. after markForRefetch(). Here the
	 *  state is forced. */
	@Test public void testSameEditionImportedIfNotFetched() throws Exception {
		XmlSupport.forceEditionAndFetchState(mWoT, identity(mA), 5, FetchState.NotFetched);
		importFixture(Keys.REQUEST_A, 5, "a-v1.xml");
		assertGolden("a-v1-at-5");
	}

	/** Not well-formed XML: the edition is marked as ParsingFailed, nothing else changes. */
	@Test public void testMalformedXML() throws Exception {
		importFixture(Keys.REQUEST_A, 2, "a-malformed.xml");
		assertGolden("a-malformed-at-2");
	}

	/** A parse error after a successfully imported edition: the trust list of the old edition
	 *  is kept, the identity is at the new edition with ParsingFailed. */
	@Test public void testParseErrorAfterFetchedEdition() throws Exception {
		importFixture(Keys.REQUEST_A, 1, "a-v1.xml");
		importFixture(Keys.REQUEST_A, 2, "a-malformed.xml");
		assertEquals(FetchState.ParsingFailed, identity(mA).getCurrentEditionFetchState());
		assertGolden("a-v1-then-malformed-at-2");
	}

	/** Identity element Version="2" (a future XML format) is rejected: ParsingFailed. */
	@Test public void testFormatVersionTooNew() throws Exception {
		importFixture(Keys.REQUEST_A, 2, "a-format-version-2.xml");
		assertGolden("a-malformed-at-2");
	}

	/** PublishesTrustList="true" without TrustList element: NullPointerException while
	 *  parsing, thus ParsingFailed. */
	@Test public void testTrustListElementMissing() throws Exception {
		importFixture(Keys.REQUEST_A, 2, "a-trustlist-element-missing.xml");
		assertGolden("a-malformed-at-2");
	}

	/** A trustee URI which is not a FreenetURI at all fails the parsing of the whole file. */
	@Test public void testUnparseableTrusteeURI() throws Exception {
		importFixture(Keys.REQUEST_A, 2, "a-unparseable-trustee-uri.xml");
		assertGolden("a-malformed-at-2");
	}

	/** A trustee URI which is a valid FreenetURI but no SSK / USK (here a CHK) is only detected
	 *  during the import: the transaction is rolled back and the edition marked ParsingFailed.
	 *  The trust list, contexts and properties of edition 1 are kept.
	 *  On "next" the contexts and properties of the failed edition 2 were stored although its
	 *  trust list was rolled back: importIdentity() modified the Identity object before the
	 *  trust list import and the db4o rollback did not revert the object in memory. The rewrite
	 *  refreshes the object from the database after the rollback. */
	@Test public void testCHKTrusteeURI() throws Exception {
		importFixture(Keys.REQUEST_A, 1, "a-v1.xml");
		importFixture(Keys.REQUEST_A, 2, "a-chk-trustee-uri.xml");
		assertEquals(FetchState.ParsingFailed, identity(mA).getCurrentEditionFetchState());
		assertGolden("a-v1-then-chk-trustee-at-2");
	}

	/** A trustee USK with invalid extra bytes (unknown encryption algorithm), unknown, published
	 *  by an identity with capacity: creating the trustee throws MalformedURLException, the
	 *  import is rolled back, ParsingFailed. Nothing of the failed edition is stored.
	 *  On "next" the nickname, PublishesTrustList and contexts of the failed edition were stored,
	 *  see {@link #testCHKTrusteeURI()}; as nicknames cannot change, the nickname of an edition
	 *  which failed to import was permanent. */
	@Test public void testInvalidTrusteeKeysWithCapacity() throws Exception {
		importFixture(Keys.REQUEST_A, 2, "a-invalid-usk-trustee.xml");
		assertEquals(FetchState.ParsingFailed, identity(mA).getCurrentEditionFetchState());
		assertGolden("a-invalid-usk-trustee-at-2");
	}

	/** A trustee USK whose routing key is too short to be an identity ID (but which is a
	 *  syntactically valid FreenetURI), unknown, published by an identity with capacity:
	 *  creating the trustee fails, the import is rolled back, ParsingFailed. Nothing of the failed
	 *  edition is stored ("next": same as {@link #testInvalidTrusteeKeysWithCapacity()}). */
	@Test public void testShortRoutingKeyTrusteeWithCapacity() throws Exception {
		importFixture(Keys.REQUEST_A, 2, "a-short-routing-key-trustee.xml");
		assertEquals(FetchState.ParsingFailed, identity(mA).getCurrentEditionFetchState());
		assertGolden("a-short-routing-key-trustee-at-2");
	}

	/** Same as {@link #testShortRoutingKeyTrusteeWithCapacity()} for B, who has no capacity:
	 *  the lookup of the unknown trustee does not validate the ID, and creating it is not
	 *  attempted, so the invalid trustee is silently skipped: Fetched. */
	@Test public void testShortRoutingKeyTrusteeWithoutCapacity() throws Exception {
		importFixture(Keys.REQUEST_B, 2, "b-short-routing-key-trustee.xml");
		assertEquals(FetchState.Fetched, identity(mB).getCurrentEditionFetchState());
		assertGolden("b-short-routing-key-trustee-at-2");
	}

	/** B has score 0 and capacity 0: the trust list is imported for known trustees only (S),
	 *  unknown ones (C, the USK with an invalid crypto key) are silently skipped, no edition
	 *  hint is accepted. */
	@Test public void testPublisherWithoutCapacity() throws Exception {
		importFixture(Keys.REQUEST_B, 1, "b-v1.xml");
		assertEquals(FetchState.Fetched, identity(mB).getCurrentEditionFetchState());
		assertGolden("b-v1-without-capacity");
	}

	/** PublishesTrustList changing from true to false deletes all trusts given by the
	 *  publisher. The identities created from the old trust list stay. */
	@Test public void testPublishesTrustListTrueToFalse() throws Exception {
		importFixture(Keys.REQUEST_A, 1, "a-v1.xml");
		importFixture(Keys.REQUEST_A, 2, "a-no-trustlist.xml");
		assertEquals(0, mWoT.getGivenTrusts(identity(mA)).size());
		assertGolden("a-v1-then-no-trustlist");
	}

	/** Missing Name attribute: the nickname stays null, everything else is imported. */
	@Test public void testMissingNickname() throws Exception {
		importFixture(Keys.REQUEST_A, 1, "a-no-name.xml");
		assertNull(identity(mA).getNickname());
		assertEquals(FetchState.Fetched, identity(mA).getCurrentEditionFetchState());
		assertGolden("a-no-name");
	}

	/** An identity without score (M2) is not wanted: its XML is ignored. */
	@Test public void testUnwantedIdentityIgnored() throws Exception {
		String before = dump();
		importFixture(Keys.REQUEST_M2, 1, "a-v1.xml");
		assertEquals(before, dump());
	}

	/** XML of an unknown identity (M3) is ignored. */
	@Test public void testUnknownIdentityIgnored() throws Exception {
		String before = dump();
		importFixture(Keys.REQUEST_M3, 1, "a-v1.xml");
		assertEquals(before, dump());
	}

	/** More than MAX_IDENTITY_XML_TRUSTEE_AMOUNT (512) Trust elements: ParsingFailed. */
	@Test public void testTooManyTrustValues() throws Exception {
		StringBuilder xml = new StringBuilder();
		xml.append("<?xml version=\"1.1\" encoding=\"UTF-8\" standalone=\"no\"?>\n");
		xml.append("<WebOfTrust Version=\"20\">\n");
		xml.append("<Identity Name=\"Alice\" PublishesTrustList=\"true\" Version=\"1\">\n");
		xml.append("<TrustList>\n");
		for(int i = 0; i < XMLTransformer.MAX_IDENTITY_XML_TRUSTEE_AMOUNT + 1; ++i) {
			xml.append("<Trust Comment=\"\" Identity=\"" + XmlSupport.syntheticRequestURI(i)
				+ "\" Value=\"1\"/>\n");
		}
		xml.append("</TrustList>\n</Identity>\n</WebOfTrust>\n");
		importXML(Keys.REQUEST_A, 2, xml.toString());
		assertGolden("a-malformed-at-2");
	}

	/** Exactly 512 Trust elements are accepted. */
	@Test public void testMaxTrustValuesAccepted() throws Exception {
		StringBuilder xml = new StringBuilder();
		xml.append("<?xml version=\"1.1\" encoding=\"UTF-8\" standalone=\"no\"?>\n");
		xml.append("<WebOfTrust Version=\"20\">\n");
		xml.append("<Identity Name=\"Alice\" PublishesTrustList=\"true\" Version=\"1\">\n");
		xml.append("<TrustList>\n");
		for(int i = 0; i < XMLTransformer.MAX_IDENTITY_XML_TRUSTEE_AMOUNT; ++i) {
			xml.append("<Trust Comment=\"\" Identity=\"" + XmlSupport.syntheticRequestURI(i)
				+ "\" Value=\"1\"/>\n");
		}
		xml.append("</TrustList>\n</Identity>\n</WebOfTrust>\n");
		importXML(Keys.REQUEST_A, 2, xml.toString());
		assertEquals(FetchState.Fetched, identity(mA).getCurrentEditionFetchState());
		assertEquals(XMLTransformer.MAX_IDENTITY_XML_TRUSTEE_AMOUNT,
			mWoT.getGivenTrusts(identity(mA)).size());
	}

	/** A file larger than MAX_IDENTITY_XML_BYTE_SIZE (1 MiB) is rejected: ParsingFailed. */
	@Test public void testTooLargeFile() throws Exception {
		String valid = XmlSupport.readFixture("import/a-v1.xml");
		StringBuilder padding = new StringBuilder("<!-- ");
		while(padding.length() < XMLTransformer.MAX_IDENTITY_XML_BYTE_SIZE)
			padding.append("padding padding padding padding padding padding padding padding\n");
		padding.append(" -->\n");
		importXML(Keys.REQUEST_A, 2, valid + padding);
		assertGolden("a-malformed-at-2");
	}

	/** XML of the receiver's own identity O (e.g. after restoreOwnIdentity()), here a file
	 *  whose trust list contains O itself: the self-trust is refused (InvalidParameterException),
	 *  the import is rolled back, ParsingFailed at raw edition 1. The contexts and properties of
	 *  the OwnIdentity are kept.
	 *  On "next" they were replaced by those of the failed file (context "TNR" was lost), see
	 *  {@link #testCHKTrusteeURI()}. */
	@Test public void testImportOwnIdentity() throws Exception {
		importFixture(Keys.REQUEST_O, 1, "a-v1.xml");
		assertGolden("o-imports-a-v1");
	}

}
