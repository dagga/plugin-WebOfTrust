/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.TimeZone;

import org.junit.Before;
import org.junit.Test;

import freenet.keys.FreenetURI;
import freenet.support.Base64;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.exceptions.InvalidParameterException;
import plugins.WebOfTrust.introduction.IntroductionPuzzle;
import plugins.WebOfTrust.introduction.IntroductionPuzzle.PuzzleType;

/**
 * Non-regression test (TNR) of the XML of the identity introduction (the solution of a puzzle)
 * and of introduction puzzles, see XMLTransformer exportIntroduction() / importIntroduction() /
 * exportIntroductionPuzzle() / importIntroductionPuzzle(). Plan section T1.4.
 * This fills the purpose of the empty stubs XMLTransformerTest.testExportIntroductionPuzzle()
 * and testImportIntroductionPuzzle(), with golden files.
 *
 * Uses the receiving WoT of {@link XmlReceiverBase}; its OwnIdentity O has the context
 * "Introduction" so it may receive introductions. */
public final class IntroductionXmlGoldenTest extends XmlReceiverBase {

	private static final String PUZZLE_DATA_BASE64 = "VE5SOiBub3QgcmVhbGx5IGEgSlBFRyBpbWFnZQABAv8=";

	private static final String PUZZLE_UUID = "c0ffee00-0000-4000-8000-00000000000";

	/**
	 * Makes the puzzle dates independent of the JVM's default time zone and of the order of the
	 * test methods.
	 *
	 * CURRENT BEHAVIOUR, looks like a bug: IntroductionPuzzle.mDateFormat is static, but its time
	 * zone is set to UTC in an *instance* initializer (IntroductionPuzzle.java:43-45, a missing
	 * "static"). Until the first IntroductionPuzzle object is constructed in the JVM, the static
	 * functions generateRequestURI() and getDateFromRequestURI() thus use the default time
	 * zone: with TZ=CET, importIntroductionPuzzle() of a puzzle downloaded from the URI of day
	 * 2020-01-01 stored the date of insertion 2019-12-31 (and its getRequestURI() then pointed
	 * to day 2019-12-31). Constructing a puzzle here first pins the behaviour "after the first
	 * puzzle was constructed", i.e. UTC. */
	@Before public void setUpPuzzleDateFormat() throws Exception {
		new IntroductionPuzzle(mWoT, mWoT.getOwnIdentityByID(mO), PUZZLE_UUID + "0@" + mO,
			PuzzleType.Captcha, "image/jpeg", new byte[] { 1 }, utc("2020-01-01"),
			utc("2099-12-31"), 0);
	}

	private static Date utc(String yyyyMMdd) throws Exception {
		SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd");
		f.setTimeZone(TimeZone.getTimeZone("UTC"));
		return f.parse(yyyyMMdd);
	}

	private static String format(Date d) {
		SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'");
		f.setTimeZone(TimeZone.getTimeZone("UTC"));
		return f.format(d);
	}

	private static String dumpPuzzle(IntroductionPuzzle p) {
		return "class=" + p.getClass().getSimpleName() + "\n"
		     + "id=" + p.getID() + "\n"
		     + "inserter=" + p.getInserter().getID() + "\n"
		     + "type=" + p.getType() + "\n"
		     + "mimeType=" + p.getMimeType() + "\n"
		     + "dateOfInsertion=" + format(p.getDateOfInsertion()) + "\n"
		     + "validUntil=" + format(p.getValidUntilDate()) + "\n"
		     + "index=" + p.getIndex() + "\n"
		     + "data=" + Base64.encodeStandard(p.getData()) + "\n"
		     + "wasSolved=" + p.wasSolved() + "\n"
		     + "wasInserted=" + p.wasInserted() + "\n"
		     + "requestURI=" + p.getRequestURI() + "\n";
	}

	private Identity importIntroduction(String fixture) throws Exception {
		String xml = XmlSupport.readFixture("introduction/" + fixture);
		synchronized(mWoT) { // Required by the JavaDoc of importIntroduction()
			OwnIdentity owner = mWoT.getOwnIdentityByID(mO);
			return mWoT.getXMLTransformer().importIntroduction(owner,
				new ByteArrayInputStream(xml.getBytes(XmlSupport.UTF8)));
		}
	}

	/** XML which a solver of a puzzle uploads: the request URI of its identity, here of the
	 *  receiver's own identity O. */
	@Test public void testExportIntroduction() throws Exception {
		ByteArrayOutputStream os = new ByteArrayOutputStream();
		mWoT.getXMLTransformer().exportIntroduction(mWoT.getOwnIdentityByID(mO), os);
		String xml = XmlSupport.canonicalize(new String(os.toByteArray(), XmlSupport.UTF8));
		GoldenFiles.assertMatches("xml/introduction/export-introduction.next.xml", xml);
	}

	/** Introduction of an unknown identity C at edition 5: C is created with raw edition 0 and
	 *  the edition only as hint, the puzzle owner O trusts it with 0. */
	@Test public void testImportIntroductionOfUnknownIdentity() throws Exception {
		Identity c = importIntroduction("introduction-c.xml");
		assertEquals(Keys.REQUEST_C.replace("/WoT/0", "/WebOfTrust/0"),
			c.getRequestURI().toString());
		assertEquals(0, Compat.getRawEdition(c));
		assertEquals(5, c.getLatestEditionHint());
		assertEquals(0, mWoT.getTrust(mO, c.getID()).getValue());
		assertGolden("import-introduction-unknown-identity");
	}

	/** Introduction of an identity which O already trusts: the existing trust is kept, the
	 *  edition hint of the introduction is ignored for known identities. */
	@Test public void testImportIntroductionOfTrustedIdentity() throws Exception {
		mWoT.setTrust(mO, mWoT.addIdentity(Keys.REQUEST_C).getID(), (byte)42, "already trusted");
		String before = dump();
		Identity c = importIntroduction("introduction-c.xml");
		assertEquals(42, mWoT.getTrust(mO, c.getID()).getValue());
		assertEquals(before, dump());
	}

	/** Introduction of an identity which is known but not trusted by O: the trust 0 is added,
	 *  the edition hint of the introduction is ignored. */
	@Test public void testImportIntroductionOfKnownIdentity() throws Exception {
		mWoT.addIdentity(Keys.REQUEST_C);
		Identity c = importIntroduction("introduction-c.xml");
		assertEquals(0, mWoT.getTrust(mO, c.getID()).getValue());
		assertEquals(0, c.getLatestEditionHint());
	}

	/** Version="2" of the IdentityIntroduction element is rejected, nothing changes. */
	@Test public void testImportIntroductionVersionTooNew() throws Exception {
		String before = dump();
		try {
			importIntroduction("introduction-version-2.xml");
			fail("Version 2 must be rejected");
		} catch(InvalidParameterException e) {}
		assertEquals(before, dump());
	}

	/** An introduction is rejected if the puzzle owner does not have the context
	 *  "Introduction" anymore, nothing changes. */
	@Test public void testImportIntroductionWithoutIntroductionContext() throws Exception {
		mWoT.removeContext(mO, IntroductionPuzzle.INTRODUCTION_CONTEXT);
		String before = dump();
		try {
			importIntroduction("introduction-c.xml");
			fail("Must be rejected without context " + IntroductionPuzzle.INTRODUCTION_CONTEXT);
		} catch(InvalidParameterException e) {}
		assertEquals(before, dump());
	}

	/** Puzzle of O, as uploaded by the IntroductionServer: ID, Type, MimeType, ValidUntil (day
	 *  only, UTC) and the Base64 data. */
	@Test public void testExportIntroductionPuzzle() throws Exception {
		OwnIdentity o = mWoT.getOwnIdentityByID(mO);
		IntroductionPuzzle puzzle = new IntroductionPuzzle(mWoT, o, PUZZLE_UUID + "1@" + mO,
			PuzzleType.Captcha, "image/jpeg", Base64.decodeStandard(PUZZLE_DATA_BASE64),
			utc("2020-01-01"), new Date(utc("2099-12-31").getTime() + 12 * 60 * 60 * 1000), 3);
		ByteArrayOutputStream os = new ByteArrayOutputStream();
		mWoT.getXMLTransformer().exportIntroductionPuzzle(puzzle, os);
		String xml = XmlSupport.canonicalize(new String(os.toByteArray(), XmlSupport.UTF8));
		GoldenFiles.assertMatches("xml/introduction/export-puzzle.next.xml", xml);
	}

	/** A's identity file gives it the context "Introduction", which is required to import its
	 *  puzzles. */
	private FreenetURI importAAndGetPuzzleURI(String day, int index) throws Exception {
		importFixture(Keys.REQUEST_A, 1, "a-v1.xml");
		Identity a = identity(mA);
		assertTrue(a.hasContext(IntroductionPuzzle.INTRODUCTION_CONTEXT));
		return IntroductionPuzzle.generateRequestURI(a, utc(day), index);
	}

	private void importPuzzle(FreenetURI uri, String fixture) throws Exception {
		String xml = XmlSupport.readFixture("introduction/" + fixture);
		mWoT.getXMLTransformer().importIntroductionPuzzle(uri,
			new ByteArrayInputStream(xml.getBytes(XmlSupport.UTF8)));
	}

	/** Puzzle of A downloaded from the URI of day 2020-01-01, index 3: the date and index come
	 *  from the URI, the rest from the XML. */
	@Test public void testImportIntroductionPuzzle() throws Exception {
		FreenetURI uri = importAAndGetPuzzleURI("2020-01-01", 3);
		GoldenFiles.assertMatches("xml/introduction/puzzle-uri.next.txt", uri.toString() + "\n");
		importPuzzle(uri, "puzzle-a.xml");
		IntroductionPuzzle p
			= mWoT.getIntroductionPuzzleStore().getByID(PUZZLE_UUID + "a@" + mA);
		GoldenFiles.assertMatches("xml/introduction/import-puzzle.next.txt", dumpPuzzle(p));

		// Importing the same puzzle again fails
		try {
			importPuzzle(uri, "puzzle-a.xml");
			fail("Duplicate puzzle must be rejected");
		} catch(IllegalArgumentException e) {}
		assertEquals(1, mWoT.getIntroductionPuzzleStore().getNonOwnCaptchaAmount(false));
	}

	/** Version="2" of the IntroductionPuzzle element is rejected. */
	@Test public void testImportIntroductionPuzzleVersionTooNew() throws Exception {
		FreenetURI uri = importAAndGetPuzzleURI("2020-01-01", 3);
		try {
			importPuzzle(uri, "puzzle-a-version-2.xml");
			fail("Version 2 must be rejected");
		} catch(InvalidParameterException e) {}
		assertEquals(0, mWoT.getIntroductionPuzzleStore().getNonOwnCaptchaAmount(false));
	}

	/** An expired puzzle is rejected by the IntroductionPuzzle constructor. */
	@Test public void testImportExpiredIntroductionPuzzle() throws Exception {
		FreenetURI uri = importAAndGetPuzzleURI("2020-01-01", 4);
		try {
			importPuzzle(uri, "puzzle-a-expired.xml");
			fail("Expired puzzle must be rejected");
		} catch(IllegalArgumentException e) {}
		assertEquals(0, mWoT.getIntroductionPuzzleStore().getNonOwnCaptchaAmount(false));
	}

	/** A puzzle of an identity without the context "Introduction" is rejected. */
	@Test public void testImportIntroductionPuzzleOfIdentityWithoutContext() throws Exception {
		importFixture(Keys.REQUEST_A, 1, "a-no-name.xml"); // Context "Freetalk" only
		FreenetURI uri = IntroductionPuzzle.generateRequestURI(identity(mA), utc("2020-01-01"), 3);
		try {
			importPuzzle(uri, "puzzle-a.xml");
			fail("Puzzle of identity without introduction context must be rejected");
		} catch(IllegalArgumentException e) {}
		assertEquals(0, mWoT.getIntroductionPuzzleStore().getNonOwnCaptchaAmount(false));
	}

}
