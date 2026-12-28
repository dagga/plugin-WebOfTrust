/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.db4o.ext.Db4oException;
import com.db4o.ext.StoredClass;
import com.db4o.query.Query;

import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.database.ObjectSet;

/** Tests what WoT needs of {@link Db4oDatabase} besides what every implementation of
 *  {@link plugins.WebOfTrust.database.Database} must do, and what only db4o does. */
public final class Db4oDatabaseTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	private File mFile;

	private Db4oDatabase mDatabase;

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	@Before public void setUp() throws Exception {
		// Only the WebOfTrustInterface of the objects, its own database stays empty.
		mWoT = constructEmptyWebOfTrust();
		mFile = new File(mTempFolder.newFolder(), "test.db4o");
		open();
	}

	@After public void tearDown() {
		mDatabase.close();
	}

	private void open() {
		mDatabase = new Db4oDatabase(Db4oDatabaseFile.openContainer(mFile, false));
	}

	/** The function without the Database would use the one of mWoT. */
	@SuppressWarnings("deprecation")
	private Identity initialize(Identity identity) {
		identity.initializeTransient(mWoT, mDatabase);
		return identity;
	}

	private Identity addIdentity(String nickname, long edition) throws Exception {
		Identity identity
			= initialize(new Identity(mWoT, getRandomRequestURI(), nickname, true));
		identity.forceSetEdition(edition);
		identity.setProperty("key", nickname);
		identity.storeWithoutCommit();
		return identity;
	}

	private List<Identity> getIdentities() {
		plugins.WebOfTrust.database.Query query = mDatabase.query();
		query.constrain(Identity.class);
		return query.<Identity>execute().toList();
	}

	@Test public void testRefreshObject() throws Exception {
		Identity identity = addIdentity("Alice", 1);
		mDatabase.commit();

		identity.forceSetEdition(2);
		assertEquals(2, identity.getRequestURI().getEdition());
		mDatabase.activate(identity, 1);
		assertEquals("Activation must keep the change", 2, identity.getRequestURI().getEdition());

		mDatabase.refresh(identity);
		assertEquals(1, identity.getRequestURI().getEdition());
		assertEquals("Alice", identity.getProperty("key"));
	}

	@Test public void testRefreshCollection() throws Exception {
		Identity identity = addIdentity("Alice", 1);
		mDatabase.commit();

		identity.setProperty("key", "changed");
		mDatabase.refresh(identity.mProperties);
		assertEquals("Alice", identity.getProperty("key"));
	}

	@Test public void testRefreshIgnoresObjectsWhichAreNotStored() throws Exception {
		mDatabase.refresh(null);

		List<String> list = new ArrayList<String>();
		list.add("a");
		mDatabase.refresh(list);
		assertEquals(1, list.size());
	}

	/** The constants of an enum are shared by all objects which refer to them. */
	@Test public void testDeletingAnIdentityKeepsTheFetchStates() throws Exception {
		Identity alice = addIdentity("Alice", 1);
		addIdentity("Bob", 1);
		mDatabase.commit();
		int before = countFetchStates();
		assertTrue(before > 0);

		alice.deleteWithoutCommit();
		mDatabase.commit();
		assertEquals(before, countFetchStates());

		alice = null;
		mDatabase.close();
		open();
		List<Identity> identities = getIdentities();
		assertEquals(1, identities.size());
		Identity bob = initialize(identities.get(0));
		assertEquals("Bob", bob.getNickname());
		assertSame(FetchState.NotFetched, bob.getCurrentEditionFetchState());
	}

	private int countFetchStates() {
		StoredClass c = mDatabase.getContainer().storedClass(FetchState.class.getName());
		return c.getIDs().length;
	}

	/** db4o itself would commit the transaction. */
	@Test public void testCloseDoesNotCommit() throws Exception {
		addIdentity("Alice", 1);
		mDatabase.commit();
		addIdentity("Bob", 1);
		assertEquals(2, getIdentities().size());

		mDatabase.close();
		assertTrue(mDatabase.isClosed());
		mDatabase.close(); // Does nothing

		open();
		assertEquals(1, getIdentities().size());
	}

	@Test public void testIsDatabaseFailure() {
		assertTrue(mDatabase.isDatabaseFailure(new Db4oException("test")));
		assertFalse(mDatabase.isDatabaseFailure(new RuntimeException("test")));
	}

	/** {@link SortedObjectSet} replaces the sorting by db4o, the order must not have changed. */
	@Test public void testSortedObjectSetHasSameOrderAsDb4o() throws Exception {
		for(int size = 0; size <= 60; ++size) {
			// Few different values, so there are many equal ones.
			if(size > 0)
				addIdentity("Identity" + size, mRandom.nextInt(1 + mRandom.nextInt(8)));

			assertSameOrderAsDb4o(false);
			assertSameOrderAsDb4o(true);
		}
	}

	private void assertSameOrderAsDb4o(final boolean descending) {
		Query query = mDatabase.getContainer().query();
		query.constrain(Identity.class);
		query.sortBy(new Comparator<Identity>() {
			@Override public int compare(Identity a, Identity b) {
				int result = Long.compare(getEdition(a), getEdition(b));
				return descending ? -result : result;
			}
		});
		List<Identity> expected = new ArrayList<Identity>(query.<Identity>execute());

		plugins.WebOfTrust.database.Query unsorted = mDatabase.query();
		unsorted.constrain(Identity.class);
		ObjectSet<Identity> actual = new SortedObjectSet<Identity>(
			unsorted.<Identity>execute(), this::getEdition, descending);
		assertEquals(expected.size(), actual.size());
		for(int i = 0; i < expected.size(); ++i)
			assertSame(expected.get(i), actual.get(i));
	}

	private long getEdition(Identity identity) {
		return initialize(identity).getRequestURI().getEdition();
	}

}
