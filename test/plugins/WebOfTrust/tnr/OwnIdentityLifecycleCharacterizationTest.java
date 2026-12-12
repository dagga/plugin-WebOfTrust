/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.introduction.captcha.CaptchaFactory1;

/**
 * Non-regression test (TNR) T5: Characterizes the lifecycle of an {@link OwnIdentity}:
 * create, trusts in both directions, contexts, properties, fetched / inserted editions,
 * {@link WebOfTrust#deleteOwnIdentity(String)}, {@link WebOfTrust#restoreOwnIdentity(FreenetURI)}
 * with an insert URI edition lower / equal / higher than the known edition, delete again.
 * Also restoring an identity which exists as non-own identity, and two OwnIdentitys trusting
 * each other.
 *
 * Related Mantis issues: 6466 (not all dates preserved on delete), 6468 (AssertionError /
 * IdentityFetcher commands on delete), 6475 (markForRefetch() upon OwnIdentity).
 *
 * The state after each step is pinned in golden files in test/fixtures/lifecycle/, see
 * {@link LifecycleTranscript} for the format. The dates are pinned as relations to the dates
 * before the step ("unchanged", "new", "epoch", ...) so the files are deterministic.
 * The behavior of the IdentityFetcher rewrite branch differs on purpose, see
 * test/fixtures/lifecycle/EXPECTED-DIFFERENCES-rewrite.md; it is pinned in the *.rewrite.txt
 * files there. */
public final class OwnIdentityLifecycleCharacterizationTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	private ErrorLogRecorder mErrors;

	private LifecycleTranscript mTranscript;

	private final String mIdO = idOf(Keys.REQUEST_O);
	private final String mIdA = idOf(Keys.REQUEST_A);
	private final String mIdB = idOf(Keys.REQUEST_B);
	private final String mIdS = idOf(Keys.REQUEST_S);
	private final String mIdC = idOf(Keys.REQUEST_C);
	private final String mIdM1 = idOf(Keys.REQUEST_M1);
	private final String mIdM2 = idOf(Keys.REQUEST_M2);

	@Before public void setUp() {
		mWoT = constructEmptyWebOfTrust();
		// The unit test WebOfTrust has no seed identities, createOwnIdentity() logs that for each
		// seed. The seeds differ between branches, so ignore it.
		mErrors = new ErrorLogRecorder().ignore("SHOULD NOT HAPPEN: Seed identity not known")
			.install();
		mTranscript = new LifecycleTranscript(mWoT, mErrors)
			.alias(mIdO, "O").alias(mIdA, "A").alias(mIdB, "B").alias(mIdS, "S")
			.alias(mIdC, "C").alias(mIdM1, "M1").alias(mIdM2, "M2");
	}

	@After public void tearDown() {
		mErrors.uninstall();
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private static String idOf(String requestURI) {
		try {
			return Identity.IdentityID.constructAndValidateFromURI(new FreenetURI(requestURI))
				.toString();
		} catch(Exception e) {
			throw new RuntimeException(e);
		}
	}

	private OwnIdentity own(String id) throws Exception {
		return mWoT.getOwnIdentityByID(id);
	}

	/**
	 * Steps common to the full lifecycle tests: OwnIdentity O with trusts in both directions,
	 * contexts, properties, a fetched trust list of S which trusts O, an inserted edition 5 and
	 * introduction puzzles; then O is deleted. */
	private void createPopulateAndDeleteO() throws Exception {
		mTranscript.step("createOwnIdentity O and A", new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, "TNR");
				mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_A), "A", true, "TNR");
			}});
		mTranscript.step("Context, property, trusts O -> S 100, O -> C -5, A -> O 50, A -> S 75",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.addContext(mIdO, "Lifecycle");
				mWoT.setProperty(mIdO, "TnrKey", "TnrValue");
				mWoT.addIdentity(Keys.REQUEST_S);
				mWoT.addIdentity(Keys.REQUEST_C);
				mWoT.setTrust(mIdO, mIdS, (byte)100, "S is good");
				mWoT.setTrust(mIdO, mIdC, (byte)-5, "C is bad");
				mWoT.setTrust(mIdA, mIdO, (byte)50, "A likes O");
				mWoT.setTrust(mIdA, mIdS, (byte)75, "A likes S");
			}});
		mTranscript.step("Edition 3 of S fetched: S -> O 80 (hint 7), S -> M1 60 (hint 2)",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				new IdentityXml("S", true).context("TNR")
					.trust(Keys.REQUEST_O, 7, 80, "S likes O")
					.trust(Keys.REQUEST_M1, 2, 60, "S likes M1")
					.importAs(mWoT, Keys.REQUEST_S, 3);
			}});
		mTranscript.step("Edition 5 of O inserted", new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				Compat.simulateInsert(own(mIdO), 5);
			}});
		mTranscript.step("2 introduction puzzles of O generated", new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				CaptchaFactory1 factory = new CaptchaFactory1();
				OwnIdentity o = own(mIdO);
				factory.generatePuzzle(mWoT.getIntroductionPuzzleStore(), o);
				factory.generatePuzzle(mWoT.getIntroductionPuzzleStore(), o);
			}});
		// The Trusts and Scores are re-created with new dates.
		// On "next" (Mantis 6466) the replacement Identity also gets new added / lastChanged
		// dates and the edition hint 7 received from S is lost (becomes the edition 5).
		mTranscript.step("deleteOwnIdentity(O)", new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.deleteOwnIdentity(mIdO);
			}});
	}

	/** {@link #createPopulateAndDeleteO()}, then restore O with the given edition in the insert
	 *  URI, the restore completes by fetching O's own edition, O is inserted again and deleted
	 *  again. */
	private void fullLifecycle(final long restoreEdition, String goldenFile) throws Exception {
		createPopulateAndDeleteO();
		mTranscript.step("restoreOwnIdentity(O, insert URI edition " + restoreEdition
				+ ", known edition 5)", new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.restoreOwnIdentity(
					new FreenetURI(Keys.INSERT_O).setSuggestedEdition(restoreEdition));
			}});
		final long fetched = Math.max(restoreEdition, 5);
		mTranscript.step("Own edition " + fetched + " of O fetched: O -> S 100, O -> C -5",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				new IdentityXml("O", true).context("Introduction").context("Lifecycle")
					.context("TNR").property("IntroductionPuzzleCount", "10")
					.property("TnrKey", "TnrValue")
					.trust(Keys.REQUEST_S, 3, 100, "S is good")
					.trust(Keys.REQUEST_C, 0, -5, "C is bad")
					.importAs(mWoT, Keys.REQUEST_O, fetched);
			}});
		mTranscript.step("Edition " + (fetched + 1) + " of O inserted",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				Compat.simulateInsert(own(mIdO), fetched + 1);
			}});
		mTranscript.step("deleteOwnIdentity(O) again", new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.deleteOwnIdentity(mIdO);
			}});
		GoldenFiles.assertMatches(goldenFile, mTranscript.getText());
	}

	@Test public void testFullLifecycle_RestoreWithLowerEdition() throws Exception {
		fullLifecycle(2, "lifecycle/full-lifecycle-restore-lower-edition.txt");
	}

	@Test public void testFullLifecycle_RestoreWithEqualEdition() throws Exception {
		fullLifecycle(5, "lifecycle/full-lifecycle-restore-equal-edition.txt");
	}

	@Test public void testFullLifecycle_RestoreWithHigherEdition() throws Exception {
		fullLifecycle(9, "lifecycle/full-lifecycle-restore-higher-edition.txt");
	}

	/** Restore with an edition higher than the known one, then delete before the restore has
	 *  completed, i.e. before the edition was fetched. On the rewrite the replacement Identity
	 *  must restart at edition 0 and only keep the edition as hint. */
	@Test public void testDeleteOfUnfetchedRestore() throws Exception {
		createPopulateAndDeleteO();
		mTranscript.step("restoreOwnIdentity(O, insert URI edition 9, known edition 5)",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.restoreOwnIdentity(new FreenetURI(Keys.INSERT_O).setSuggestedEdition(9));
			}});
		mTranscript.step("deleteOwnIdentity(O) before edition 9 was fetched",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.deleteOwnIdentity(mIdO);
			}});
		// CURRENT BEHAVIOUR, looks like a bug: The unfetchable edition 9 of the aborted restore was
		// kept by deleteOwnIdentity(), so restoring with a lower edition is impossible now.
		mTranscript.step("restoreOwnIdentity(O, insert URI edition 3)",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.restoreOwnIdentity(new FreenetURI(Keys.INSERT_O).setSuggestedEdition(3));
			}});
		GoldenFiles.assertMatches("lifecycle/delete-of-unfetched-restore.txt",
			mTranscript.getText());
	}

	/** Restore of an identity which was never seen, then immediate delete. */
	@Test public void testRestoreUnknownThenDelete() throws Exception {
		mTranscript.step("restoreOwnIdentity(O, insert URI edition 5), O unknown",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.restoreOwnIdentity(new FreenetURI(Keys.INSERT_O).setSuggestedEdition(5));
			}});
		mTranscript.step("deleteOwnIdentity(O)", new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.deleteOwnIdentity(mIdO);
			}});
		mTranscript.step("deleteOwnIdentity(O) of the non-own identity",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.deleteOwnIdentity(mIdO);
			}});
		GoldenFiles.assertMatches("lifecycle/restore-unknown-then-delete.txt",
			mTranscript.getText());
	}

	/** Restore of an identity which exists as fetched non-own identity with given and received
	 *  trusts, then delete, then restore again with a higher edition. */
	@Test public void testRestoreOfExistingNonOwnIdentity() throws Exception {
		mTranscript.step("createOwnIdentity O, O -> B 100, O -> S 40",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, "TNR");
				mWoT.addIdentity(Keys.REQUEST_B);
				mWoT.addIdentity(Keys.REQUEST_S);
				mWoT.setTrust(mIdO, mIdB, (byte)100, "B is good");
				mWoT.setTrust(mIdO, mIdS, (byte)40, "S is ok");
			}});
		mTranscript.step("Edition 4 of B fetched: B -> S 50 (hint 6), B -> O 30 (hint 1), "
				+ "B -> M2 70 (hint 3)", new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				new IdentityXml("B", true).context("TNR").context("Introduction")
					.property("BKey", "BValue")
					.trust(Keys.REQUEST_S, 6, 50, "B likes S")
					.trust(Keys.REQUEST_O, 1, 30, "B likes O")
					.trust(Keys.REQUEST_M2, 3, 70, "B likes M2")
					.importAs(mWoT, Keys.REQUEST_B, 4);
			}});
		mTranscript.step("restoreOwnIdentity(B, insert URI edition 2, known edition 4)",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.restoreOwnIdentity(new FreenetURI(Keys.INSERT_B).setSuggestedEdition(2));
			}});
		mTranscript.step("deleteOwnIdentity(B) before the restore completed",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.deleteOwnIdentity(mIdB);
			}});
		mTranscript.step("restoreOwnIdentity(B, insert URI edition 10, known edition 4)",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.restoreOwnIdentity(new FreenetURI(Keys.INSERT_B).setSuggestedEdition(10));
			}});
		// CURRENT BEHAVIOUR, looks like a bug: The restore above has re-created the given trusts
		// of B with trusterEdition 10 although they are from edition 4. Thus when edition 10 is
		// fetched, the trusts which B does not give anymore in edition 10 are not recognized as
		// obsolete by getGivenTrustsOfDifferentEdition() and are not removed.
		mTranscript.step("Own edition 10 of B fetched: only B -> S 55",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				new IdentityXml("B", true).context("TNR").context("Introduction")
					.property("BKey", "BValue")
					.trust(Keys.REQUEST_S, 6, 55, "B likes S more")
					.importAs(mWoT, Keys.REQUEST_B, 10);
			}});
		mTranscript.step("restoreOwnIdentity(B) while B is an OwnIdentity",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.restoreOwnIdentity(new FreenetURI(Keys.INSERT_B));
			}});
		GoldenFiles.assertMatches("lifecycle/restore-of-existing-non-own-identity.txt",
			mTranscript.getText());
	}

	/** Mantis 6475: Two OwnIdentitys trusting each other. Score computation calls
	 *  markForRefetch() upon the trusted OwnIdentity, which logs an error. */
	@Test public void testTwoOwnIdentitiesTrustingEachOther() throws Exception {
		mTranscript.step("createOwnIdentity O and A", new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, "TNR");
				mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_A), "A", true, "TNR");
			}});
		// On "next" (Mantis 6475) trusting an OwnIdentity makes the Score computation call
		// markForRefetch() upon it, which logs an error. The rewrite doesn't.
		mTranscript.step("O -> A 100", new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.setTrust(mIdO, mIdA, (byte)100, "O likes A");
			}});
		mTranscript.step("A -> O 100", new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.setTrust(mIdA, mIdO, (byte)100, "A likes O");
			}});
		mTranscript.step("O -> A 0 (capacity of A in O's tree becomes 0)",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.setTrust(mIdO, mIdA, (byte)0, "O is neutral to A");
			}});
		mTranscript.step("O -> A 1 (capacity of A in O's tree changes from 0 to > 0)",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.setTrust(mIdO, mIdA, (byte)1, "O likes A a bit");
			}});
		mTranscript.step("Edition 2 of A inserted", new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				Compat.simulateInsert(own(mIdA), 2);
			}});
		mTranscript.step("deleteOwnIdentity(A)", new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.deleteOwnIdentity(mIdA);
			}});
		mTranscript.step("restoreOwnIdentity(A, insert URI without edition change)",
				new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.restoreOwnIdentity(new FreenetURI(Keys.INSERT_A));
			}});
		mTranscript.step("removeTrust O -> A", new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.removeTrust(mIdO, mIdA);
			}});
		mTranscript.step("deleteOwnIdentity(O)", new LifecycleTranscript.Step() {
			@Override public void run() throws Exception {
				mWoT.deleteOwnIdentity(mIdO);
			}});
		GoldenFiles.assertMatches("lifecycle/two-own-identities-trusting-each-other.txt",
			mTranscript.getText());
	}

}
