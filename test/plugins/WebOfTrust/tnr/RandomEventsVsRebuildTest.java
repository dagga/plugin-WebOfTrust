/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import freenet.crypt.DummyRandomSource;
import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;

/**
 * Non-regression test T2.3: After a long random sequence of all kinds of changes
 * ({@link #doRandomChangesToWOT(int)}: creating, deleting and restoring OwnIdentitys, adding
 * identities, setting and removing trusts), the incrementally maintained {@link Score}s must equal
 * the Scores of a fresh database which is built from the final OwnIdentitys and trusts only,
 * i.e. Scores must not depend on the history. */
public final class RandomEventsVsRebuildTest extends AbstractJUnit4BaseTest {

	/** Seed of {@link #testFixedSeed()}, so it always does the same events. */
	static final long FIXED_SEED = 7047;

	static final int EVENTS = 150;

	private WebOfTrust mWoT;

	@Before public void setUp() {
		mWoT = constructEmptyWebOfTrust();
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Test public void testFixedSeed() throws Exception {
		mRandom = new DummyRandomSource(FIXED_SEED);
		randomEventsThenRebuild();
	}

	/** Uses the seed of the test run, see {@link plugins.WebOfTrust.RandomSeeds}. */
	@Test public void testRandomSeed() throws Exception {
		randomEventsThenRebuild();
	}

	private void randomEventsThenRebuild() throws Exception {
		List<Identity> identities = addRandomIdentities(2, 20);
		addRandomTrustValues(identities, 80);
		doRandomChangesToWOT(EVENTS);

		final List<String> ownInsertURIs = new ArrayList<String>();
		final List<String> otherRequestURIs = new ArrayList<String>();
		final List<String[]> trusts = new ArrayList<String[]>();
		String expectedScores;
		String expectedTrusts;
		synchronized(mWoT) {
			for(OwnIdentity o : mWoT.getAllOwnIdentities())
				ownInsertURIs.add(o.getInsertURI().toString());
			for(Identity i : mWoT.getAllNonOwnIdentities())
				otherRequestURIs.add(i.getRequestURI().toString());
			for(Trust t : mWoT.getAllTrusts()) {
				trusts.add(new String[] { t.getTruster().getID(), t.getTrustee().getID(),
					Byte.toString(t.getValue()) });
			}
			expectedScores = scores(mWoT);
			expectedTrusts = trusts(mWoT);
		}
		assertTrue(trusts.size() > 50);
		assertTrue(ownInsertURIs.size() > 2);

		WebOfTrust rebuilt = constructEmptyWebOfTrust();
		try {
			Collections.shuffle(ownInsertURIs, mRandom);
			for(String uri : ownInsertURIs) {
				rebuilt.createOwnIdentity(new freenet.keys.FreenetURI(uri), "Rebuilt", false,
					null);
			}
			Collections.shuffle(otherRequestURIs, mRandom);
			for(String uri : otherRequestURIs)
				rebuilt.addIdentity(uri);
			Collections.shuffle(trusts, mRandom);
			for(String[] t : trusts) {
				TrustAccess.setTrust(rebuilt, rebuilt.getIdentityByID(t[0]),
					rebuilt.getIdentityByID(t[1]), Byte.parseByte(t[2]), "Rebuilt");
			}

			assertEquals(expectedTrusts, trusts(rebuilt));
			assertEquals(expectedScores, scores(rebuilt));
			assertTrue(rebuilt.verifyAndCorrectStoredScores());
			assertTrue(mWoT.verifyAndCorrectStoredScores());
		} finally {
			rebuilt.terminate();
		}
	}

	/** The section "Scores" of the {@link CanonicalDump}. */
	private static String scores(WebOfTrust wot) {
		CanonicalDump d = new CanonicalDump();
		List<String> lines = new ArrayList<String>();
		synchronized(wot) {
			for(Score s : wot.getAllScores())
				lines.add(d.dumpScore(s));
		}
		Collections.sort(lines);
		return lines.size() + " Scores\n" + join(lines);
	}

	/** Truster, trustee and value of all trusts; not the comments and editions. */
	private static String trusts(WebOfTrust wot) {
		List<String> lines = new ArrayList<String>();
		synchronized(wot) {
			for(Trust t : wot.getAllTrusts()) {
				lines.add(t.getTruster().getID() + " -> " + t.getTrustee().getID() + " value="
					+ t.getValue());
			}
		}
		Collections.sort(lines);
		return lines.size() + " Trusts\n" + join(lines);
	}

	private static String join(List<String> lines) {
		StringBuilder s = new StringBuilder();
		for(String line : lines)
			s.append(line).append('\n');
		return s.toString();
	}

}
