/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static java.util.Arrays.asList;
import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.tnr.Keys;
import plugins.WebOfTrust.tnr.XmlReceiverBase;

/**
 * Tests of {@link XMLTransformer#importIdentity(FreenetURI, java.io.InputStream)} for the
 * behaviour of the IdentityFetcher rewrite which the non-regression tests of package
 * {@link plugins.WebOfTrust.tnr} cannot pin because their golden files describe branch "next":
 * - A trust list import which fails must be rolled back entirely and the edition must be marked
 *   as {@link FetchState#ParsingFailed}. The Identity object is modified before the trust list
 *   is imported, so the rollback must also revert the object in memory.
 *
 * The receiving WoT and the XML files are those of the non-regression tests, see
 * {@link XmlReceiverBase} and test/fixtures/xml/import/. */
public final class XMLTransformerTrustListImportTest extends XmlReceiverBase {

	/**
	 * Edition 2 of A contains a CHK URI as trustee, which makes the import of its trust list throw
	 * after the Identity was already marked as fetched at edition 2 and after the first trust
	 * values of the edition were stored.
	 * Nothing of edition 2 may stay, neither in the database nor in memory: A is ParsingFailed at
	 * edition 2 with the attributes and the trust list of edition 1. */
	@Test public void testFailedTrustListImportIsRolledBack() throws Exception {
		importFixture(Keys.REQUEST_A, 1, "a-v1.xml");
		Identity a = identity(mA);
		assertEquals(FetchState.Fetched, a.getCurrentEditionFetchState());
		String afterV1 = dump();

		importFixture(Keys.REQUEST_A, 2, "a-chk-trustee-uri.xml");

		a = identity(mA);
		assertEquals(FetchState.ParsingFailed, a.getCurrentEditionFetchState());
		assertEquals(2, a.getLastFetchedEdition());
		assertEquals(1, a.getLastFetchedMaybeValidEdition());
		assertEquals("Alice", a.getNickname());
		assertEquals(asList("Freetalk", "Introduction"), sorted(a.getContexts()));
		assertEquals(2, a.getProperties().size());
		assertEquals("10", a.getProperties().get("IntroductionPuzzleCount"));
		assertEquals(5, mWoT.getGivenTrusts(a).size());
		for(Trust t : mWoT.getGivenTrusts(a))
			assertEquals(1, t.getTrusterEdition());

		assertEqualsExceptIdentity(afterV1, dumpPersisted(), mA);
	}

	/**
	 * Same as {@link #testFailedTrustListImportIsRolledBack()} for a failure on the first edition
	 * which is imported: A trust list containing a trustee URI which is not a valid identity URI
	 * (invalid crypto key). The nickname of the broken file must not become permanent. */
	@Test public void testFailedFirstImportIsRolledBack() throws Exception {
		String before = dump();

		importFixture(Keys.REQUEST_A, 2, "a-invalid-usk-trustee.xml");

		Identity a = identity(mA);
		assertEquals(FetchState.ParsingFailed, a.getCurrentEditionFetchState());
		assertEquals(2, a.getLastFetchedEdition());
		assertEquals(1, a.getLastFetchedMaybeValidEdition());
		assertEquals(null, a.getNickname());
		assertEquals(false, a.doesPublishTrustList());
		assertEquals(0, a.getContexts().size());
		assertEquals(0, a.getProperties().size());
		assertEquals(0, mWoT.getGivenTrusts(a).size());

		assertEqualsExceptIdentity(before, dumpPersisted(), mA);
	}

	/**
	 * The trust list of a-v1.xml contains a trust value for the receiver's OwnIdentity O. If it is
	 * imported as an edition of O itself that is a self-trust, which is invalid: the import must
	 * fail without storing anything of it, i.e. the OwnIdentity keeps its contexts and trust
	 * values. */
	@Test public void testFailedImportOfOwnIdentityIsRolledBack() throws Exception {
		String before = dump();

		importFixture(Keys.REQUEST_O, 1, "a-v1.xml");

		OwnIdentity o = mWoT.getOwnIdentityByID(mO);
		assertEquals(FetchState.ParsingFailed, o.getCurrentEditionFetchState());
		assertEquals(1, o.getLastFetchedEdition());
		assertEquals("TNRReceiver", o.getNickname());
		assertEquals(asList("Introduction", "TNR"), sorted(o.getContexts()));
		assertEquals(3, mWoT.getGivenTrusts(o).size());

		assertEqualsExceptIdentity(before, dumpPersisted(), mO);
	}

	/** A failed import must not leave a trust list import in progress or anything else which
	 *  prevents importing the next edition. */
	@Test public void testImportAfterFailedImport() throws Exception {
		importFixture(Keys.REQUEST_A, 1, "a-v1.xml");
		importFixture(Keys.REQUEST_A, 2, "a-chk-trustee-uri.xml");
		assertEquals(FetchState.ParsingFailed, identity(mA).getCurrentEditionFetchState());

		importFixture(Keys.REQUEST_A, 3, "a-v2-changed.xml");

		Identity a = identity(mA);
		assertEquals(FetchState.Fetched, a.getCurrentEditionFetchState());
		assertEquals(3, a.getLastFetchedEdition());
		for(Trust t : mWoT.getGivenTrusts(a))
			assertEquals(3, t.getTrusterEdition());

		dumpPersisted();
	}

	private static List<String> sorted(List<String> list) {
		ArrayList<String> result = new ArrayList<>(list);
		Collections.sort(result);
		return result;
	}

	/** Asserts that two dumps of {@link plugins.WebOfTrust.tnr.CanonicalDump} are equal except
	 *  for the line of the given Identity (in the identity section). */
	private static void assertEqualsExceptIdentity(String expected, String actual, String id) {
		assertEquals(withoutIdentityLine(expected, id), withoutIdentityLine(actual, id));
	}

	private static String withoutIdentityLine(String dump, String id) {
		StringBuilder sb = new StringBuilder();
		for(String line : dump.split("\n")) {
			if(line.startsWith(id + " type="))
				continue;
			sb.append(line).append('\n');
		}
		return sb.toString();
	}

}
