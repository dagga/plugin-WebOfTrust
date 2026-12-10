/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import com.db4o.ext.ExtObjectContainer;
import com.db4o.query.Query;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.network.input.EditionHint;
import plugins.WebOfTrust.network.input.IdentityDownloaderFast.StartDownloadCommand;

/**
 * Tests that {@link WebOfTrust#createSeedIdentities()}, which runs at every startup after the
 * IdentityDownloaders were started, notifies them when it raises the edition of an existing seed
 * identity which we want to download. */
public final class SeedIdentitiesFetcherNotificationTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	private Identity mSeed;

	private long mSeedEdition;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		createSeedIdentities();
		String seedURI = WebOfTrustInterface.SEED_IDENTITIES[0];
		mSeedEdition = new FreenetURI(seedURI).getEdition();
		assertTrue(mSeedEdition > 10);
		mSeed = mWoT.getIdentityByURI(seedURI);
	}

	/** An existing user: An OwnIdentity trusts the seeds, and the seed was downloaded at an older
	 *  edition than the one of the seed list. */
	@Test public void testRaisedEditionOfTrustedSeed() throws Exception {
		addRandomOwnIdentities(1);
		assertTrue(mWoT.shouldFetchIdentity(mSeed));
		setOlderFetchedEdition();
		deleteDownloaderStateOfSeeds();

		createSeedIdentities();

		mSeed = mWoT.getIdentityByID(mSeed.getID());
		assertEquals(mSeedEdition, mSeed.getNextEditionToFetch());
		assertEquals(FetchState.NotFetched, mSeed.getCurrentEditionFetchState());
		// IdentityDownloaderFast was notified as the OwnIdentity trusts the seed directly.
		assertEquals(1, getStartDownloadCommands(mSeed).size());
		// IdentityDownloaderSlow was notified and created an EditionHint from the Trust of the
		// OwnIdentity, which carries the edition of the seed list.
		List<EditionHint> hints = getEditionHints(mSeed);
		assertEquals(1, hints.size());
		assertEquals(mSeedEdition, hints.get(0).getEdition());
		assertTrue(mWoT.verifyDatabaseIntegrity());
	}

	/** A new user without OwnIdentity: We don't download the seeds yet, so there is nothing to
	 *  notify. */
	@Test public void testRaisedEditionOfUntrustedSeed() throws Exception {
		assertEquals(false, mWoT.shouldFetchIdentity(mSeed));
		setOlderFetchedEdition();

		createSeedIdentities();

		mSeed = mWoT.getIdentityByID(mSeed.getID());
		assertEquals(mSeedEdition, mSeed.getNextEditionToFetch());
		assertEquals(FetchState.NotFetched, mSeed.getCurrentEditionFetchState());
		assertEquals(0, getStartDownloadCommands(mSeed).size());
		assertTrue(mWoT.verifyDatabaseIntegrity());
	}

	/** Running it again without a change of the seed list changes nothing. */
	@Test public void testUnchangedEditionOfTrustedSeed() throws Exception {
		addRandomOwnIdentities(1);
		// The Score computation of the OwnIdentity's creation called markForRefetch() on the seed,
		// which decreased the edition of the NotFetched seed, so the first run raises it again.
		deleteDownloaderStateOfSeeds();
		createSeedIdentities();
		assertEquals(mSeedEdition, mWoT.getIdentityByID(mSeed.getID()).getNextEditionToFetch());

		deleteDownloaderStateOfSeeds();
		Identity before = mWoT.getIdentityByID(mSeed.getID()).clone();

		createSeedIdentities();

		assertEquals(before, mWoT.getIdentityByID(mSeed.getID()));
		assertEquals(0, getStartDownloadCommands(mSeed).size());
		assertEquals(0, getEditionHints(mSeed).size());
	}

	private void createSeedIdentities() throws Exception {
		Method m = WebOfTrust.class.getDeclaredMethod("createSeedIdentities");
		m.setAccessible(true);
		m.invoke(mWoT);
	}

	private void setOlderFetchedEdition() throws Exception {
		synchronized(mWoT) {
			Identity seed = mWoT.getIdentityByID(mSeed.getID());
			seed.forceSetEdition(mSeedEdition - 10);
			seed.forceSetCurrentEditionFetchState(FetchState.Fetched);
			seed.storeAndCommit();
			assertEquals(mSeedEdition - 9, seed.getNextEditionToFetch());
		}
	}

	private List<StartDownloadCommand> getStartDownloadCommands(Identity identity) {
		synchronized(mWoT) {
			Query q = mWoT.getDatabase().query();
			q.constrain(StartDownloadCommand.class);
			q.descend("mIdentityID").constrain(identity.getID());
			@SuppressWarnings("unchecked")
			List<StartDownloadCommand> result = q.execute();
			return result;
		}
	}

	private List<EditionHint> getEditionHints(Identity target) {
		synchronized(mWoT) {
			Query q = mWoT.getDatabase().query();
			q.constrain(EditionHint.class);
			q.descend("mTargetIdentity").constrain(target).identity();
			@SuppressWarnings("unchecked")
			List<EditionHint> result = q.execute();
			for(EditionHint h : result)
				h.initializeTransient(mWoT);
			return result;
		}
	}

	/** {@link #deleteDownloaderState(Identity)} of all seeds: The OwnIdentity trusts all of them
	 *  and createSeedIdentities() processes all of them. */
	private void deleteDownloaderStateOfSeeds() throws Exception {
		for(String seedURI : WebOfTrustInterface.SEED_IDENTITIES)
			deleteDownloaderState(mWoT.getIdentityByURI(seedURI));
	}

	/**
	 * Deletes the {@link StartDownloadCommand}s and {@link EditionHint}s of the given Identity
	 * to observe whether new ones are created:
	 * - The DownloadScheduler of IdentityDownloaderFast doesn't run in unit tests, so the command
	 *   which the creation of the OwnIdentity queued would still be there.
	 * - IdentityDownloaderSlow.storeStartFetchCommandWithoutCommit() currently does assert(false)
	 *   if EditionHints for the Identity exist already. That is a separate issue of
	 *   IdentityDownloaderSlow, it must accept being called again for an Identity which it
	 *   already downloads. */
	private void deleteDownloaderState(Identity identity) {
		synchronized(mWoT) {
		synchronized(mWoT.getIdentityDownloaderController()) {
			ExtObjectContainer db = mWoT.getDatabase();
			synchronized(Persistent.transactionLock(db)) {
				for(StartDownloadCommand c : getStartDownloadCommands(identity))
					db.delete(c);
				for(EditionHint h : getEditionHints(identity))
					db.delete(h);
				db.commit();
			}
		}
		}
		assertEquals(0, getStartDownloadCommands(identity).size());
		assertEquals(0, getEditionHints(identity).size());
	}
}
