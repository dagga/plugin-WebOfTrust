/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import static org.junit.Assert.assertEquals;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.WebOfTrustInterface;

/**
 * Non-regression test T7.3: Pins the list of seed identities
 * (WebOfTrustInterface.SEED_IDENTITIES), and what WebOfTrust.createSeedIdentities(), which runs
 * at every startup, does with it.
 *
 * The IdentityFetcher rewrite branch had the seed list of 2020 (with Toad, zidel and operhiem1,
 * which are no longer active, without HieronymusCH, Adilson_Lanpo and ArneBab, and with older
 * editions). Merging it as is would have reverted the seed list, this test would then fail.
 * Since the seed list of "next" was merged into it, only {@link #testUpdateExistingSeeds()}
 * differs there. */
public final class SeedIdentitiesTest extends AbstractJUnit4BaseTest {

	/** The seeds of commit 830a28c5 "Add 3 new seed identities, remove 3 inactive ones". */
	static final List<String> EXPECTED_SEEDS = Arrays.asList(
		// xor
		"USK@QeTBVWTwBldfI-lrF~xf0nqFVDdQoSUghT~PvhyJ1NE,OjEywGD063La2H-IihD7iYtZm3rC0BP6UTvvwyF5Zh4,AQACAAE/WebOfTrust/1615",
		// Bombe (non-personal seed-only identity)
		"USK@o2~q8EMoBkCNEgzLUL97hLPdddco9ix1oAnEa~VzZtg,X~vTpL2LSyKvwQoYBx~eleI2RF6QzYJpzuenfcKDKBM,AQACAAE/WebOfTrust/24098",
		// HieronymusCH
		"USK@-wFZ6ezwU3QgvM1u8~uiLbtjxSQ19tuqn4Q94lvTrwE,7Cyi6MgbnwnQmXQcLdl8y~snFUtrEle3bghkqwNLoMw,AQACAAE/WebOfTrust/7070",
		// Adilson_Lanpo
		"USK@8AEGotJKXJ4ABJy1gKjls4SrrzpshQNoEMAbu0IFA94,blTuIOwf7k9p1R2GCfJSPSaOFzsuXLrFujOnV1Irjag,AQACAAE/WebOfTrust/11821",
		// ArneBab
		"USK@6~ZDYdvAgMoUfG6M5Kwi7SQqyS-gTcyFeaNN1Pf3FvY,OSOT4OEeg4xyYnwcGECZUX6~lnmYrZsz05Km7G7bvOQ,AQACAAE/WebOfTrust/16903"
	);

	private WebOfTrust mWoT;

	@Before public void setUp() {
		mWoT = constructEmptyWebOfTrust();
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	static String[] getSeeds() throws Exception {
		Field f = WebOfTrustInterface.class.getDeclaredField("SEED_IDENTITIES");
		f.setAccessible(true);
		return (String[])f.get(null);
	}

	private void createSeedIdentities() {
		TrustAccess.invoke(mWoT, "createSeedIdentities", new Class<?>[0]);
	}

	@Test public void testSeedList() throws Exception {
		assertEquals(EXPECTED_SEEDS, Arrays.asList(getSeeds()));
	}

	/** A new database gets all seeds, at their edition, not fetched yet. */
	@Test public void testCreateSeedIdentities() throws Exception {
		createSeedIdentities();
		String dump = new CanonicalDump().dump(mWoT);
		GoldenFiles.assertMatches("seeds/create-seed-identities.txt", dump);

		synchronized(mWoT) {
			assertEquals(EXPECTED_SEEDS.size(), mWoT.getAllIdentities().size());
			for(String seed : EXPECTED_SEEDS) {
				Identity i = mWoT.getIdentityByURI(seed);
				assertEquals(new FreenetURI(seed).getEdition(), Compat.getRawEdition(i));
				assertEquals(FetchState.NotFetched, i.getCurrentEditionFetchState());
			}
		}

		// Running it again, as at every startup, changes nothing.
		createSeedIdentities();
		assertEquals(dump, new CanonicalDump().dump(mWoT));
	}

	/**
	 * A new OwnIdentity trusts all seeds with 100.
	 *
	 * Notice in the golden file: The seeds are then NotFetched at the edition before the one of the
	 * seed list. The Score computation calls Identity.markForRefetch() when WoT starts fetching an
	 * identity, which decreases the edition of a NotFetched identity (see
	 * {@link RefetchSemanticsTest}), so the edition of the seed list is not the first one tried. */
	@Test public void testCreateOwnIdentityTrustsSeeds() throws Exception {
		createSeedIdentities();
		mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "O", true, "TNR");
		GoldenFiles.assertMatches("seeds/own-identity-trusts-seeds.txt",
			new CanonicalDump().dump(mWoT));
	}

	/**
	 * An existing database: The seeds exist in various fetch states when createSeedIdentities()
	 * runs at startup. On "next" a seed whose edition is lower than the one of the seed list
	 * gets the edition of the list and NotFetched (the editions in between are skipped), a seed
	 * with a higher edition is not changed.
	 *
	 * Difference on the rewrite, pinned in existing-seeds-after.rewrite.txt: a seed whose next
	 * edition to fetch is the edition of the list (here: Fetched at the edition before) is not
	 * changed. */
	@Test public void testUpdateExistingSeeds() throws Exception {
		String[] seeds = getSeeds();
		long[] editionOffsets = { -1, +10, -100, -1000, 0 };
		FetchState[] states = { FetchState.Fetched, FetchState.Fetched, FetchState.ParsingFailed,
			FetchState.NotFetched, FetchState.Fetched };
		for(int i = 0; i < seeds.length && i < states.length; ++i) {
			Identity seed = mWoT.addIdentity(seeds[i]);
			seed.forceSetEdition(new FreenetURI(seeds[i]).getEdition() + editionOffsets[i]);
			seed.forceSetCurrentEditionFetchState(states[i]);
			TrustAccess.storeAndCommit(mWoT, seed);
		}
		GoldenFiles.assertMatches("seeds/existing-seeds-before.txt",
			new CanonicalDump().dump(mWoT));
		createSeedIdentities();
		GoldenFiles.assertMatches("seeds/existing-seeds-after.txt",
			new CanonicalDump().dump(mWoT));
	}

}
