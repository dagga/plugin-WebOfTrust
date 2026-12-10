/* This code is part of WoT, a plugin for Freenet. It is distributed 
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import java.net.MalformedURLException;

import plugins.WebOfTrust.util.CurrentTimeUTC;

import plugins.WebOfTrust.exceptions.DuplicateTrustException;
import plugins.WebOfTrust.exceptions.InvalidParameterException;
import plugins.WebOfTrust.exceptions.NotTrustedException;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;

/**
 * @author xor (xor@freenetproject.org)
 * @author Julien Cornuwel (batosai@freenetproject.org)
 */
public class TrustTest extends AbstractJUnit3BaseTest {
	
	private String uriA = "USK@MF2Vc6FRgeFMZJ0s2l9hOop87EYWAydUZakJzL0OfV8,fQeN-RMQZsUrDha2LCJWOMFk1-EiXZxfTnBT8NEgY00,AQACAAE/WoT/0";
	private String uriB = "USK@R3Lp2s4jdX-3Q96c0A9530qg7JsvA9vi2K0hwY9wG-4,ipkgYftRpo0StBlYkJUawZhg~SO29NZIINseUtBhEfE,AQACAAE/WoT/0";
	private Identity a;
	private Identity b;


	@Override
	protected void setUp() throws Exception {
		super.setUp();

		a = new Identity(mWoT, uriA, "A", true); a.storeWithoutCommit();
		b = new Identity(mWoT, uriB, "B", true); b.storeWithoutCommit();
		
		Trust trust = new Trust(mWoT, a,b,(byte)100,"test"); trust.storeWithoutCommit();
		Persistent.checkedCommit(mWoT.getDatabase(), this);
		
		// TODO: Modify the test to NOT keep a reference to the identities as member variables so the followig also garbage collects them.
		flushCaches();
	}
	
	public void testClone() throws DuplicateTrustException, NotTrustedException, IllegalArgumentException, IllegalAccessException, InterruptedException {
		final Trust original = mWoT.getTrust(a, b);
		
		Thread.sleep(10); // Trust contains Date mLastChangedDate which might not get properly cloned.
		assertFalse(CurrentTimeUTC.get().equals(original.getDateOfLastChange()));
		
		final Trust clone = original.clone();
		
		assertEquals(original, clone);
		assertNotSame(original, clone);
		
		testClone(Persistent.class, original, clone);
		testClone(Trust.class, original, clone);
	}
	
	public void testConstructor() throws InvalidParameterException {		
		try {
			new Trust(mWoT, a, null, (byte)100, "test");
			fail("Constructor allows trustee to be null");
		}
		catch(NullPointerException e) { }
		
		try {
			new Trust(mWoT, null, a, (byte)100, "test");
			fail("Constructor allows truster to be null");
		}
		catch(NullPointerException e) {}
		
		try {
			new Trust(mWoT, a, b, (byte)-101, "test");
			fail("Constructor allows values less than -100");
		}
		catch(InvalidParameterException e) {}
		
		try {
			new Trust(mWoT, a, b, (byte)101, "test");
			fail("Constructor allows values higher than 100");
		}
		catch(InvalidParameterException e) {}
		
		try { 
			new Trust(mWoT, a, a, (byte)100, "test");
			fail("Constructor allows self-referential trust values");
		}
		catch(InvalidParameterException e) { }
	}
	
	public void testSerializeDeserialize() throws DuplicateTrustException, NotTrustedException {
		final Trust original = mWoT.getTrust(a, b);
		final Trust deserialized = (Trust)Persistent.deserialize(mWoT, original.serialize());
		
		assertNotSame(original, deserialized);
		assertEquals(original, deserialized);
		
		assertNotSame(original.getTruster(), deserialized.getTruster());
		assertEquals(original.getTruster(), deserialized.getTruster());	// Trust.equals() only checks the ID
		
		assertNotSame(original.getTrustee(), deserialized.getTrustee());
		assertEquals(original.getTrustee(), deserialized.getTrustee());	// Trust.equals() only checks the ID
	}

	/**
	 * Deserializing the old version of a {@link Trust} which {@link WebOfTrust#setTrustWithoutCommit(
	 * Identity, Identity, long, byte, String)} stores in a {@link SubscriptionManager.Notification}
	 * during the import of a new edition of the truster's trust list:
	 * {@link XMLTransformer#importIdentity(freenet.keys.FreenetURI, java.io.InputStream)} marks
	 * the new edition of the truster as fetched before it updates the Trusts, so the snapshot of
	 * the old Trust has the previous {@link Trust#getTrusterEdition()} but references a clone of
	 * the truster which is fetched at the new edition.
	 * The snapshot isn't a state of the database, so {@link Persistent#deserialize(
	 * WebOfTrustInterface, byte[])} must not fail on the mismatch of the editions, which
	 * {@link Trust#startupDatabaseIntegrityTest()} checks for Trusts in the database. */
	public void testSerializeDeserialize_OldVersionDuringTrustListImport()
			throws DuplicateTrustException, NotTrustedException {
		
		final Trust trust = mWoT.getTrust(a, b);
		trust.getTruster().onFetchedAndParsedSuccessfully(3);
		trust.getTruster().storeWithoutCommit();
		trust.trusterEditionUpdated();
		trust.storeWithoutCommit();
		Persistent.checkedCommit(mWoT.getDatabase(), this);
		assertEquals(3, trust.getTrusterEdition());
		assertTrue(trust.startupDatabaseIntegrityTestBoolean());
		
		// What setTrustWithoutCommit() does to store the old version of the Trust: clone() clones
		// the truster as well.
		final Trust oldVersion = trust.clone();
		// What importIdentity() of edition 4 did before. We do it on the clone of the truster
		// to not modify the database.
		oldVersion.getTruster().onFetchedAndParsedSuccessfully(4);
		
		final Trust deserialized = (Trust)Persistent.deserialize(mWoT, oldVersion.serialize());
		assertEquals(oldVersion, deserialized);
		assertEquals(3, deserialized.getTrusterEdition());
		assertEquals(4, deserialized.getTruster().getLastFetchedEdition());
	}

	public void testTrust() throws DuplicateTrustException, NotTrustedException {

		Trust trust = mWoT.getTrust(a, b); 
		assertTrue(trust.getTruster() == a);
		assertTrue(trust.getTrustee() == b);
		assertTrue(trust.getValue() == 100);
		assertEquals("test", trust.getComment());
	}
	
	public void testTrustPersistence() throws MalformedURLException, UnknownIdentityException, DuplicateTrustException, NotTrustedException {
		
		mWoT.terminate();
		assertTrue(mWoT.isTerminated());
		mWoT = null;
		
		System.gc();
		System.runFinalization();
		
		mWoT = new WebOfTrust(getDatabaseFilename());
		
		a = mWoT.getIdentityByURI(uriA);
		b = mWoT.getIdentityByURI(uriB);
		Trust trust = mWoT.getTrust(a, b);
		
		assertTrue(trust.getTruster() == a);
		assertTrue(trust.getTrustee() == b);
		assertTrue(trust.getValue() == 100);
		assertEquals("test", trust.getComment());
	}
}
