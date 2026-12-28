/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import static org.junit.Assert.*;
import static plugins.WebOfTrust.database.h2.PersistentObjects.create;
import static plugins.WebOfTrust.database.h2.PersistentObjects.get;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;

/** Tests {@link H2Database#copyFrom(plugins.WebOfTrust.database.Database)}. */
public final class H2DatabaseCopyTest extends AbstractJUnit4BaseTest {

	private H2Database mSource;

	private File mFile;

	private H2Database mCopy;

	@Before public void setUp() throws Exception {
		final File directory = mTempFolder.newFolder();
		mSource = open(new File(directory, "source" + H2Database.FILE_EXTENSION));
		mFile = new File(directory, "copy" + H2Database.FILE_EXTENSION);
		mCopy = open(mFile);
	}

	@After public void tearDown() {
		mSource.close();
		mCopy.close();
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return null;
	}

	private static H2Database open(File file) {
		return H2Database.open(file, PersistentObjects.CLASSES);
	}

	private static ObjectSet<Persistent> getAll(H2Database database) {
		final Query query = database.query();
		query.constrain(Persistent.class);
		return query.execute();
	}

	@Test public void testCopyIsStoredInTheFile() {
		final OwnIdentity truster = create(OwnIdentity.class, "mID", "truster");
		final Identity trustee = create(Identity.class, "mID", "trustee");
		mSource.store(truster);
		mSource.store(trustee);
		for(int i = 0; i < 50; ++i) {
			mSource.store(create(Trust.class, "mID", "trust" + i, "mTruster", truster,
				"mTrustee", trustee, "mValue", (byte)i));
		}
		mSource.commit();

		assertEquals(52, mCopy.copyFrom(mSource));
		mCopy.close();
		mCopy = open(mFile);

		final ObjectSet<Persistent> expected = getAll(mSource);
		final ObjectSet<Persistent> copied = getAll(mCopy);
		assertEquals(52, copied.size());
		for(int i = 0; i < copied.size(); ++i) {
			assertSame(expected.get(i).getClass(), copied.get(i).getClass());
			assertEquals(mSource.getID(expected.get(i)), mCopy.getID(copied.get(i)));
			assertEquals(get(expected.get(i), "mID"), get(copied.get(i), "mID"));
		}
		assertSame(copied.get(0), get(copied.get(51), "mTruster"));
		assertSame(copied.get(1), get(copied.get(51), "mTrustee"));
		assertEquals((byte)49, get(copied.get(51), "mValue"));
	}

	/** Otherwise a reference to an object which was deleted could refer to a new one. */
	@Test public void testNewObjectsGetHigherIDsThanTheCopies() {
		final List<Identity> identities = new ArrayList<Identity>();
		for(int i = 0; i < 250; ++i) {
			identities.add(create(Identity.class, "mID", "identity" + i));
			mSource.store(identities.get(i));
		}
		mSource.commit();
		mCopy.copyFrom(mSource);
		mCopy.close();
		mCopy = open(mFile);

		final Identity identity = create(Identity.class, "mID", "new");
		mCopy.store(identity);
		mCopy.commit();
		assertTrue(mCopy.getID(identity) > mSource.getID(identities.get(249)));
		assertEquals(251, getAll(mCopy).size());
	}

}
