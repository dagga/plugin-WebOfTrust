/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static java.util.Arrays.asList;
import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

import plugins.WebOfTrust.database.Query;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.network.input.EditionHint;
import plugins.WebOfTrust.tnr.Keys;
import plugins.WebOfTrust.tnr.XmlReceiverBase;
import plugins.WebOfTrust.tnr.XmlSupport;

/**
 * Tests of the identity XML import and export of {@link XMLTransformer} for the
 * behaviour of the IdentityFetcher rewrite which the non-regression tests of package
 * {@link plugins.WebOfTrust.tnr} cannot pin because their golden files describe branch "next":
 * - A trust list import which fails must be rolled back entirely and the edition must be marked
 *   as {@link FetchState#ParsingFailed}. The Identity object is modified before the trust list
 *   is imported, so the rollback must also revert the object in memory.
 * - Edition hints are handed to the IdentityDownloader as {@link EditionHint} objects; a hint
 *   of -1 means "not fetched yet by the publisher" and must not create one.
 * - The trustee editions which {@link XMLTransformer#exportOwnIdentity(OwnIdentity,
 *   java.io.OutputStream)} publishes as such hints.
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

	/**
	 * Trustee editions of -1, as exported by the rewrite for identities it has not fetched yet,
	 * must not create {@link EditionHint}s, other editions must. Concerns a known identity (S), an
	 * unknown one (C) and the receiver's OwnIdentity (O), plus a hint of 5 for the unknown M1.
	 * The hint about the OwnIdentity must not change the OwnIdentity. */
	@Test public void testEditionHintsOfMinusOneAreIgnored() throws Exception {
		Identity oBefore = identity(mO).clone();

		importFixture(Keys.REQUEST_A, 1, "a-trustee-editions-minus-one.xml");

		assertEquals(FetchState.Fetched, identity(mA).getCurrentEditionFetchState());
		assertEquals(4, mWoT.getGivenTrusts(identity(mA)).size());
		Identity m1 = mWoT.getIdentityByURI(new FreenetURI(Keys.REQUEST_M1));
		assertEquals(asList(m1.getID() + "@5"), getEditionHintsOfSource(mA));

		Identity o = identity(mO);
		assertEquals(oBefore.getRawEdition(), o.getRawEdition());
		assertEquals(oBefore.getCurrentEditionFetchState(), o.getCurrentEditionFetchState());
		assertEquals(oBefore.getLatestEditionHint(), o.getLatestEditionHint());

		dumpPersisted();
	}

	/**
	 * {@link XMLTransformer#exportOwnIdentity(OwnIdentity, java.io.OutputStream)} exports the
	 * {@link Identity#getLastFetchedMaybeValidEdition()} of each trustee: -1 if it was never
	 * fetched, the edition before a ParsingFailed one, the fetched edition otherwise.
	 * Old versions of WoT import -1 like 0, see
	 * {@link plugins.WebOfTrust.tnr.XmlCrossVersionCompatTest}. */
	@Test public void testExportedTrusteeEditions() throws Exception {
		XmlSupport.forceEditionAndFetchState(mWoT, identity(mA), 5, FetchState.Fetched);
		XmlSupport.forceEditionAndFetchState(mWoT, identity(mB), 3, FetchState.ParsingFailed);
		
		String xml = XmlSupport.exportOwnIdentity(mWoT, mWoT.getOwnIdentityByID(mO));
		
		Matcher m = Pattern.compile("Identity=\"([^\"]*)\"").matcher(xml);
		HashMap<String, Long> editions = new HashMap<>();
		while(m.find()) {
			FreenetURI uri = new FreenetURI(m.group(1));
			editions.put(Identity.IdentityID.constructAndValidateFromURI(uri).toString(),
				uri.getEdition());
		}
		assertEquals(3, editions.size());
		assertEquals(Long.valueOf(5), editions.get(mA));
		assertEquals(Long.valueOf(2), editions.get(mB));
		assertEquals(Long.valueOf(-1), editions.get(mS));
	}

	/** @return "targetID@edition" of every {@link EditionHint} provided by the given source. */
	private List<String> getEditionHintsOfSource(String sourceID) {
		ArrayList<String> result = new ArrayList<>();
		synchronized(mWoT) {
			Query q = mWoT.getDatabase().query();
			q.constrain(EditionHint.class);
			for(Object o : q.execute()) {
				EditionHint h = (EditionHint)o;
				h.initializeTransient(mWoT);
				if(h.getSourceIdentity().getID().equals(sourceID))
					result.add(h.getTargetIdentity().getID() + "@" + h.getEdition());
			}
		}
		Collections.sort(result);
		return result;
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
