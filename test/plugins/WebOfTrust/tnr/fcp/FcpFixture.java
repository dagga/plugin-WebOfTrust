/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.fcp;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.introduction.IntroductionClient;
import plugins.WebOfTrust.introduction.IntroductionPuzzle;
import plugins.WebOfTrust.introduction.IntroductionPuzzle.PuzzleType;
import plugins.WebOfTrust.introduction.IntroductionPuzzleStore;
import plugins.WebOfTrust.tnr.Keys;
import plugins.WebOfTrust.util.jobs.MockDelayedBackgroundJob;
import freenet.keys.FreenetURI;

/**
 * The fixed database of the FCP non-regression tests (TNR): own identities, remote identities
 * imported from identity XML files (as if they had been fetched), trusts, scores, contexts,
 * properties and introduction puzzles. Everything which ends up in an FCP reply is deterministic,
 * except the VersionIDs.
 *
 * Graph:
 *
 *     O "Owner"  (OwnIdentity, publishes trust list and puzzles, contexts Freetalk, Introduction)
 *     A "Alice"  (OwnIdentity, does not publish its trust list, context Sone)
 *     S "Seed"   (fetched edition 3, publishes trust list, contexts Freetalk, Introduction)
 *     C "Carol"  (fetched edition 1, no trust list, context Sone)
 *     M1         (added, never fetched)
 *     M2, M3     (created from the trust list of S, edition hints 5 and 2)
 *     N          (added by AddIdentity only: no trust, no score)
 *
 *     O -> S 100, O -> C 50, O -> M1 -100, A -> O 75, A -> C -1
 *     S -> O 80, S -> C -20, S -> M2 40, S -> M3 0     (from the XML of S, edition 3)
 *
 * Puzzles (all of type Captcha): P1 of S, P2 and P3 of C. */
public final class FcpFixture {

	private static final Charset UTF8 = Charset.forName("UTF-8");

	public static final String PUZZLE_UUID_1 = "00000000-0000-0000-0000-000000000001";
	public static final String PUZZLE_UUID_2 = "00000000-0000-0000-0000-000000000002";
	public static final String PUZZLE_UUID_3 = "00000000-0000-0000-0000-000000000003";

	/** A syntactically valid request URI of an identity which is not in the database.
	 *  Not a real key: the routing key of {@link Keys#REQUEST_S} with another first character.
	 *  The insert keys {@link Keys#INSERT_B} and {@link Keys#INSERT_E} are not used by the
	 *  fixture either, so tests can create own identities with them. */
	public static final String REQUEST_UNKNOWN = "USK@UAOgofNsQEbT~aRqGuXwt8vI7tOeQVCrcIHrD9PvS6g,fG7LHRJhczCAApOwgaXNJO41L8wRIZj9oN37LSLZZY8,AQACAAE/WoT/0";

	/** The request URI of identity N. Not a real key: the routing key of {@link Keys#REQUEST_C}
	 *  with another first character. */
	public static final String REQUEST_N = "USK@Nd-hk0vHYg7YvK2BQsJMcUD5QSF0tDkgnnF6lnWUH0g,xTFOV9ddCQQk6vQ6G~jfL6IzRUgmfMcZJ6nuySu~NUc,AQACAAE/WoT/0";

	public final String O, A, S, C, M1, M2, M3, N;

	/** IDs of the puzzles P1 - P3. Only set by {@link #addPuzzles(WebOfTrust)}. */
	public String P1, P2, P3;

	private FcpFixture(WebOfTrust wot) throws Exception {
		OwnIdentity o = wot.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "Owner", true,
			"Freetalk");
		O = o.getID();
		wot.setPublishIntroductionPuzzles(O, true);
		wot.setProperty(O, "Freetalk.Version", "1");

		OwnIdentity a = wot.createOwnIdentity(new FreenetURI(Keys.INSERT_A), "Alice", false,
			"Sone");
		A = a.getID();
		wot.setProperty(A, "Sone.Version", "0.9.8");

		S = wot.addIdentity(Keys.REQUEST_S).getID();
		C = wot.addIdentity(Keys.REQUEST_C).getID();
		M1 = wot.addIdentity(Keys.REQUEST_M1).getID();

		wot.setTrust(O, S, (byte)100, "S is good");
		wot.setTrust(O, C, (byte)50, "Carol is ok");
		wot.setTrust(O, M1, (byte)-100, "Spammer");
		wot.setTrust(A, O, (byte)75, "My other identity");
		wot.setTrust(A, C, (byte)-1, "Carol is meh");

		importXML(wot, withEdition(Keys.REQUEST_S, 3),
			  "<Identity Version=\"1\" Name=\"Seed\" PublishesTrustList=\"true\">"
			+ "<Context Name=\"Freetalk\"/>"
			+ "<Context Name=\"Introduction\"/>"
			+ "<Property Name=\"IntroductionPuzzleCount\" Value=\"10\"/>"
			+ "<Property Name=\"Freetalk.Version\" Value=\"2\"/>"
			+ "<TrustList>"
			+ "<Trust Identity=\"" + withEdition(Keys.REQUEST_O, 0) + "\" Value=\"80\" Comment=\"Owner is nice\"/>"
			+ "<Trust Identity=\"" + withEdition(Keys.REQUEST_C, 1) + "\" Value=\"-20\" Comment=\"Carol spams sometimes\"/>"
			+ "<Trust Identity=\"" + withEdition(Keys.REQUEST_M2, 5) + "\" Value=\"40\" Comment=\"M2 via S\"/>"
			+ "<Trust Identity=\"" + withEdition(Keys.REQUEST_M3, 2) + "\" Value=\"0\" Comment=\"\"/>"
			+ "</TrustList>"
			+ "</Identity>");

		importXML(wot, withEdition(Keys.REQUEST_C, 1),
			  "<Identity Version=\"1\" Name=\"Carol\" PublishesTrustList=\"false\">"
			+ "<Context Name=\"Sone\"/>"
			+ "<Context Name=\"Introduction\"/>"
			+ "<Property Name=\"Sone.Version\" Value=\"0.9.8\"/>"
			+ "<Property Name=\"IntroductionPuzzleCount\" Value=\"5\"/>"
			+ "</Identity>");

		M2 = wot.getIdentityByURI(new FreenetURI(Keys.REQUEST_M2)).getID();
		M3 = wot.getIdentityByURI(new FreenetURI(Keys.REQUEST_M3)).getID();

		N = wot.addIdentity(REQUEST_N).getID();
	}

	public static FcpFixture populate(WebOfTrust wot) throws Exception {
		return new FcpFixture(wot);
	}

	private static String withEdition(String uri, long edition) throws Exception {
		return new FreenetURI(uri).setSuggestedEdition(edition).toString();
	}

	/** Imports the given identity XML as if it had been fetched from the given URI. */
	private static void importXML(WebOfTrust wot, String uri, String identityXML)
			throws Exception {
		String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"no\"?>"
			+ "<WebOfTrust Version=\"1\">" + identityXML + "</WebOfTrust>";
		// The return value differs between branches (void / ImportIdentityStatistics), we ignore
		// it so the source compiles on both.
		wot.getXMLTransformer().importIdentity(new FreenetURI(uri),
			new ByteArrayInputStream(xml.getBytes(UTF8)));
	}

	/**
	 * Stores the puzzles P1 - P3. Their dates depend on the current time but are not part of any
	 * FCP reply; their order by "valid until" date is fixed: P2, P1, P3 (descending). */
	public void addPuzzles(WebOfTrust wot) throws Exception {
		IntroductionPuzzleStore store = wot.getIntroductionPuzzleStore();
		long now = System.currentTimeMillis();
		long day = 24L * 60 * 60 * 1000;
		P1 = storePuzzle(wot, store, S, PUZZLE_UUID_1, now, now + 3 * day, 0, new byte[] { 1, 2, 3 });
		P2 = storePuzzle(wot, store, C, PUZZLE_UUID_2, now, now + 4 * day, 0, new byte[] { 4, 5, 6 });
		P3 = storePuzzle(wot, store, C, PUZZLE_UUID_3, now, now + 2 * day, 1, new byte[] { 7, 8 });
	}

	private static String storePuzzle(WebOfTrust wot, IntroductionPuzzleStore store,
			String inserterID, String uuid, long inserted, long validUntil, int index, byte[] data)
				throws Exception {

		Identity inserter = wot.getIdentityByID(inserterID);
		IntroductionPuzzle p = new IntroductionPuzzle(wot, inserter, uuid + "@" + inserterID,
			PuzzleType.Captcha, "image/jpeg", data, new Date(inserted), new Date(validUntil),
			index);
		synchronized(wot) {
			store.storeAndCommit(p);
		}
		return p.getID();
	}

	/** @return A sorted, human readable dump of all puzzles in the database. */
	public static String dumpPuzzles(WebOfTrust wot) throws Exception {
		List<String> lines = new ArrayList<String>();
		IntroductionPuzzleStore store = wot.getIntroductionPuzzleStore();
		synchronized(wot) {
		synchronized(store) {
			for(String uuid : new String[] { PUZZLE_UUID_1, PUZZLE_UUID_2, PUZZLE_UUID_3 }) {
				for(Identity i : wot.getAllIdentities()) {
					IntroductionPuzzle p;
					try {
						p = store.getByID(uuid + "@" + i.getID());
					} catch(Exception e) {
						continue;
					}
					Identity solver = p.wasSolved() ? p.getSolver() : null;
					lines.add(p.getID() + " type=" + p.getType() + " index=" + p.getIndex()
						+ " solved=" + p.wasSolved()
						+ " solver=" + (solver != null ? solver.getID() : "null")
						+ " solution=" + getSolution(p));
				}
			}
		}
		}
		Collections.sort(lines);
		StringBuilder s = new StringBuilder();
		s.append("# Puzzles (").append(lines.size()).append(")\n");
		for(String line : lines)
			s.append(line).append('\n');
		return s.toString();
	}

	private static String getSolution(IntroductionPuzzle p) throws Exception {
		Field f = IntroductionPuzzle.class.getDeclaredField("mSolution");
		f.setAccessible(true);
		return String.valueOf(f.get(p));
	}

	/**
	 * The unit test constructor {@link WebOfTrust#WebOfTrust(String)} does not create an
	 * {@link IntroductionClient} because its constructor needs a node, so the FCP messages
	 * "GetIntroductionPuzzles" and "SolveIntroductionPuzzle" would fail with a
	 * NullPointerException.
	 * This installs an IntroductionClient whose constructor was not run and which has only the
	 * fields set which {@link IntroductionClient#getPuzzles(String, PuzzleType, int)} and
	 * {@link IntroductionClient#solvePuzzle(String, String, String)} need: the WebOfTrust, the
	 * puzzle store, and a job which does nothing instead of the TransferThread's job.
	 * It does not fetch or insert anything.
	 * {@link #uninstallIntroductionClient(WebOfTrust)} must be called before terminating the
	 * WebOfTrust. */
	public static void installIntroductionClient(WebOfTrust wot) throws Exception {
		Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
		Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
		theUnsafe.setAccessible(true);
		Object unsafe = theUnsafe.get(null);
		Method allocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);
		IntroductionClient client
			= (IntroductionClient)allocateInstance.invoke(unsafe, IntroductionClient.class);

		setField(client, "mWoT", wot);
		setField(client, "mPuzzleStore", wot.getIntroductionPuzzleStore());
		setField(client, "mJob", MockDelayedBackgroundJob.DEFAULT);
		setField(wot, "mIntroductionClient", client);
	}

	public static void uninstallIntroductionClient(WebOfTrust wot) throws Exception {
		setField(wot, "mIntroductionClient", null);
	}

	/** Sets the field of the given name, which may be declared in a superclass. */
	static void setField(Object target, String name, Object value) throws Exception {
		for(Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
			Field f;
			try {
				f = c.getDeclaredField(name);
			} catch(NoSuchFieldException e) {
				continue;
			}
			f.setAccessible(true);
			f.set(target, value);
			return;
		}
		throw new NoSuchFieldException(name + " in " + target.getClass());
	}

}
