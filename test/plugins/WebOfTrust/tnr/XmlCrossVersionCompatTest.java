/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;

import org.junit.Test;

import freenet.keys.FreenetURI;
import freenet.support.Base64;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.WebOfTrust;

/**
 * Network compatibility of the identity XML between WoT versions (plan section T1.3): the
 * IdentityFetcher rewrite branch exports trustee URIs with the edition
 * {@code Identity.getLastFetchedMaybeValidEdition()}, which is -1 for identities which were
 * never fetched (rewrite XMLTransformer.exportOwnIdentity(), around line 281-296), whereas
 * older versions always export the raw edition, which is >= 0.
 *
 * These tests pin how the current code ("old nodes" once the rewrite is released) imports such
 * files: the publisher must not be marked as ParsingFailed, trustees are created with edition
 * hint 0, existing hints are not lowered. */
public final class XmlCrossVersionCompatTest extends XmlReceiverBase {

	/** Trustee editions -1 for a known identity whose hint is 5 (S), an unknown identity (C)
	 *  and the receiver's own identity O, plus a normal hint 5 for an unknown identity (M1). */
	@Test public void testTrusteeEditionMinusOne() throws Exception {
		Identity s = identity(mS);
		s.forceSetNewEditionHint(5);
		XmlSupport.storeAndCommit(mWoT, s);

		importFixture(Keys.REQUEST_A, 1, "a-trustee-editions-minus-one.xml");

		assertEquals(FetchState.Fetched, identity(mA).getCurrentEditionFetchState());
		assertEquals(1, Compat.getRawEdition(identity(mA)));
		assertEquals(4, mWoT.getGivenTrusts(identity(mA)).size());
		// Not lowered
		assertEquals(5, identity(mS).getLatestEditionHint());
		assertEquals(0, identity(mO).getLatestEditionHint());
		// Created with edition 0 and hint 0, not -1
		Identity c = mWoT.getIdentityByURI(new FreenetURI(Keys.REQUEST_C));
		assertEquals(0, Compat.getRawEdition(c));
		assertEquals(0, c.getLatestEditionHint());
		assertEquals(FetchState.NotFetched, c.getCurrentEditionFetchState());
		Identity m1 = mWoT.getIdentityByURI(new FreenetURI(Keys.REQUEST_M1));
		assertEquals(5, m1.getLatestEditionHint());

		assertGolden("a-trustee-editions-minus-one");
	}

	/** Edition -1 for a trustee which was fetched at edition 3: neither its edition, its fetch
	 *  state nor its hint change. */
	@Test public void testTrusteeEditionMinusOneForFetchedTrustee() throws Exception {
		XmlSupport.forceEditionAndFetchState(mWoT, identity(mS), 3, FetchState.Fetched);
		assertEquals(3, identity(mS).getLatestEditionHint());
		String before = new CanonicalDump().dumpIdentity(identity(mS));

		importFixture(Keys.REQUEST_A, 1, "a-trustee-editions-minus-one.xml");

		assertEquals(FetchState.Fetched, identity(mA).getCurrentEditionFetchState());
		assertEquals(before, new CanonicalDump().dumpIdentity(identity(mS)));
	}

	/** A receiving WoT whose OwnIdentity is B and which trusts O, so it can import the files
	 *  of {@link XmlExportGoldenTest}. */
	private WebOfTrust constructWoTTrustingO() throws Exception {
		File dataDir = mTempFolder.newFolder();
		WebOfTrust wot = new WebOfTrust(new File(dataDir, dataDir.getName() + ".db4o").toString());
		OwnIdentity b = wot.createOwnIdentity(new FreenetURI(Keys.INSERT_B), "TNRReceiverB", true,
			"TNR");
		Identity o = wot.addIdentity(Keys.REQUEST_O);
		wot.setTrust(b.getID(), o.getID(), (byte)100, "publisher");
		return wot;
	}

	private String importIntoWoTTrustingO(String xml) throws Exception {
		WebOfTrust wot = constructWoTTrustingO();
		try {
			XmlSupport.importIdentity(wot, XmlSupport.uri(Keys.REQUEST_O, 1), xml);
			Identity o = wot.getIdentityByURI(new FreenetURI(Keys.REQUEST_O));
			assertEquals(FetchState.Fetched, o.getCurrentEditionFetchState());
			assertTrue(wot.verifyDatabaseIntegrity());
			assertTrue(wot.verifyAndCorrectStoredScores());
			return new CanonicalDump().dump(wot);
		} finally {
			wot.terminate();
		}
	}

	/**
	 * The same trust list as exported by "next" (the golden file of
	 * {@link XmlExportGoldenTest#testExportOwnIdentity()}) and as the rewrite would export it
	 * (fixture o-exported-by-rewrite.xml: trustee editions -1 / 5 / 6 / 2 / -1 instead of
	 * 0 / 5 / 7 / 3 / 0), both imported by the current code: both succeed, and the resulting
	 * databases differ only in the edition hints of the trustees M1 (7 vs. 6) and M2 (3 vs. 2). */
	@Test public void testImportOfRewriteExport() throws Exception {
		String nextExport = XmlSupport.withWotVersion(
			GoldenFiles.read(GoldenFiles.getFile("xml/export-own-identity.next.xml")), 20);
		String rewriteExport = XmlSupport.readFixture("import/o-exported-by-rewrite.xml");

		String fromNext = importIntoWoTTrustingO(nextExport);
		String fromRewrite = importIntoWoTTrustingO(rewriteExport);

		GoldenFiles.assertMatches("xml/import-results/o-exported-by-next.next.txt", fromNext);
		GoldenFiles.assertMatches("xml/import-results/o-exported-by-rewrite.next.txt",
			fromRewrite);

		// The ID of an identity is its routing key in Base64.
		String m1 = Base64.encode(new FreenetURI(Keys.REQUEST_M1).getRoutingKey());
		String m2 = Base64.encode(new FreenetURI(Keys.REQUEST_M2).getRoutingKey());
		String m1Line = lineOf(fromNext, m1);
		String m2Line = lineOf(fromNext, m2);
		String expected = fromNext
			.replace(m1Line, m1Line.replace("latestEditionHint=7", "latestEditionHint=6"))
			.replace(m2Line, m2Line.replace("latestEditionHint=3", "latestEditionHint=2"));
		assertEquals(expected, fromRewrite);
	}

	/** @return The line of the identity section of the dump which starts with the given ID. */
	private static String lineOf(String dump, String id) {
		for(String line : dump.split("\n")) {
			if(line.startsWith(id + " type="))
				return line;
		}
		throw new AssertionError("Identity not in dump: " + id);
	}

}
