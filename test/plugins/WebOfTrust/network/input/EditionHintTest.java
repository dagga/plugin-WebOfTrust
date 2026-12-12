/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.network.input;

import static java.lang.Integer.signum;
import static java.util.Calendar.MILLISECOND;
import static java.util.Collections.sort;
import static java.util.concurrent.TimeUnit.DAYS;
import static java.util.concurrent.TimeUnit.HOURS;
import static org.junit.Assert.*;

import java.io.File;
import java.net.MalformedURLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.TimeZone;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.Trust.TrustID;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.exceptions.InvalidParameterException;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import freenet.keys.FreenetURI;
import plugins.WebOfTrust.util.CurrentTimeUTC;

/** Tests {@link EditionHint}. */
public class EditionHintTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWebOfTrust;


	@Before public void setUp() {
		mWebOfTrust = constructEmptyWebOfTrust();
	}

	/**
	 * Tests {@link EditionHint#encryptIdentityID(WebOfTrust, String)} and
	 * {@link EditionHint#decryptIdentityID(WebOfTrust, String)}.
	 * 
	 * (As a consequence {@link #testDencryptIdentityIDWebOfTrustString()} is empty.) */
	@Test public final void testEncryptIdentityIDWebOfTrustString() throws UnknownIdentityException,
			MalformedURLException, InvalidParameterException {
		
		File database;
		FreenetURI requestURI;
		String id;
		String encryptedID;
		// Test basic encrypt/decrypt cycle
		{
			database = mWebOfTrust.getDatabaseFile();
			Identity identity = addRandomIdentities(1).get(0);
			requestURI = identity.getRequestURI();
			
			id = identity.getID();
			encryptedID = EditionHint.encryptIdentityID(mWebOfTrust, id);
			String decryptedID = EditionHint.decryptIdentityID(mWebOfTrust, encryptedID);
			
			assertNotEquals(id, encryptedID);
			assertEquals(id, decryptedID);
			
			mWebOfTrust.terminate();
			mWebOfTrust = null;
		}
		
		// Test whether decryption works across restarts
		{
			mWebOfTrust = new WebOfTrust(database.toString());
			Identity identity = mWebOfTrust.getIdentityByURI(requestURI);
			assertEquals(id, identity.getID());
			
			assertEquals(identity.getID(), EditionHint.decryptIdentityID(mWebOfTrust, encryptedID));
			
			// Bonus checks: Encryption should also work the same
			assertEquals(encryptedID, EditionHint.encryptIdentityID(mWebOfTrust, identity.getID()));
			
			mWebOfTrust.terminate();
			mWebOfTrust = null;
		}
		
		// Test whether encryption with a different WebOfTrust instance uses a different key as it
		// is supposed to.
		{
			mWebOfTrust = constructEmptyWebOfTrust();
			Identity identity = mWebOfTrust.addIdentity(requestURI.toString());
			assertEquals(id, identity.getID());
			
			assertNotEquals(encryptedID,
				EditionHint.encryptIdentityID(mWebOfTrust, identity.getID()));
		}
	}

	/**
	 * Does nothing:
	 * {@link EditionHint#decryptIdentityID(WebOfTrust, String)} is implicitly tested by 
	 * {@link #testEncryptIdentityIDWebOfTrustString()} as well. */
	@Test public final void testDecryptIdentityIDWebOfTrustString() {
		
	}

	/**
	 * Tests {@link EditionHint#compareTo(EditionHint)} against
	 * {@link EditionHint#compareTo_ReferenceImplementation(EditionHint)}.
	 */
	@Test public final void testCompareTo() {
		
		// EditionHints consume the following input data in the constructor:
		//     sourceIdentity, targetIdentity, date, sourceCapacity, sourceScore, edition.
		// Comparison should be upon:
		//     date, sourceCapacity, sourceScore, targetIdentity.getID(), edition
		// We check sorting both for varying input values of the sorting keys as well as for
		// changes upon irrelevant values.
		
		// First step: Set up sample values for all input parameters of the constructor.
		
		ArrayList<Identity> sourceIdentities = addRandomIdentities(3);
		ArrayList<Identity> targetIdentities = addRandomIdentities(3);
		
		Date[] dates = new Date[3*3];
		Date now = CurrentTimeUTC.get();
		for(int i=0; i < 3*3; i++) {
			// Use steps of one third of a day to get multiple entries for the same day:
			// compareTo() sorting should be based upon the dates rounded to the day, hours should
			// be irrelevant. So we want collisions of days.
			dates[i] = new Date(now.getTime() - HOURS.toMillis(i * 24/3));
		}
		
		int[] capacities = WebOfTrust.capacities;
		// Scores should be rounded to {-1, 1} depending on whether they're positive/negative, so
		// we need collisions on that as well.
		int[] scores = { -Integer.MAX_VALUE, -2, -1, 0, 1, 2, Integer.MAX_VALUE };
		long[] editions = { 0, 1, 2, 3, Long.MAX_VALUE };
		
		int potentialCombinations = 
			  targetIdentities.size() * dates.length * capacities.length * scores.length
			* editions.length;
		
		ArrayList<EditionHint> unsorted = new ArrayList<>(potentialCombinations);
		
		// Step 2: Sort EditionHints of which only the fields relevant for sorting are varied.
		
		for(Identity targetIdentity : targetIdentities) {
			for(Date date : dates) {
				for(int sourceCapacity : capacities) {
					for(int sourceScore : scores) {
						for(long edition : editions) {
							EditionHint h =  EditionHint.constructSecure(
								mWebOfTrust,
								sourceIdentities.get(0),
								targetIdentity,
								date,
								sourceCapacity,
								sourceScore,
								edition
							);
							h.initializeTransient(mWebOfTrust);
							unsorted.add(h);
						}
					}
				}
			}
		}
		
		assert(unsorted.size() == potentialCombinations);
		
		ArrayList<EditionHint> sortedWithReference1 = new ArrayList<>(unsorted);
		ArrayList<EditionHint> sortedWithCompareTo1 = new ArrayList<>(unsorted);
		
		sort(sortedWithReference1, new Comparator<EditionHint>() {
			@Override public int compare(EditionHint o1, EditionHint o2) {
				return o1.compareTo_ReferenceImplementation(o2);
			}
		});
		
		sort(sortedWithCompareTo1, new Comparator<EditionHint>() {
			@Override public int compare(EditionHint o1, EditionHint o2) {
				return o1.compareTo(o2);
			}
		});
		
		assertEquals(sortedWithReference1, sortedWithCompareTo1);
		
		// Testing sorting actually is not perfectly strict: It may not hit all combinations of
		// compareTo() and thus in testing did not catch all bugs.
		// So now we test compareTo() upon all possible combinations of two of our EditionHint
		// objects.
		for(EditionHint h1 : unsorted) {
			for(EditionHint h2 : unsorted) {
				// Optimized underlying compareTo() implementations may not always return -1 or 1 in
				// the case of smaller/greater but for example the difference of the first
				// differing character of a String, see String.compareTo(). Thus use signum().
				assertEquals(
					signum(h1.compareTo_ReferenceImplementation(h2)),
					signum(h1.compareTo(h2)));
			}
		}
		
		// Step 3: Vary the fields which are irrelevant for sorting (= only the sourceIdentity
		// field) and check whether the sorting is the same as of they were constant

		// Outer loop = Vary fields which *are* relevant
		for(Identity targetIdentity : targetIdentities) {
			for(Date date : dates) {
				for(int sourceCapacity : capacities) {
					for(int sourceScore : scores) {
						for(long edition : editions) {
							EditionHint previous = null;
							
							// Inner loop = Vary fields which are not relevant
							for(Identity sourceIdentity : sourceIdentities) {
								EditionHint h =  EditionHint.constructSecure(
									mWebOfTrust,
									sourceIdentity,
									targetIdentity,
									date,
									sourceCapacity,
									sourceScore,
									edition
								);
								h.initializeTransient(mWebOfTrust);
								
								if(previous != null) {
									// compareTo() should say all are equal for the whole chain
									assertEquals(0, previous.compareTo_ReferenceImplementation(h));
									assertEquals(0, previous.compareTo(h));
								}
								
								previous = h;
							}
						}
					}
				}
			}
		}
	}

	/** Returns the given UTC date and time as a {@link Date}. Month is 1-based. */
	private static Date utc(int year, int month, int day, int hour, int minute, int second,
			int millisecond) {
		
		GregorianCalendar c = new GregorianCalendar(TimeZone.getTimeZone("UTC"));
		c.clear();
		c.set(year, month - 1 /* 0-based! */, day, hour, minute, second);
		c.set(MILLISECOND, millisecond);
		return c.getTime();
	}

	/**
	 * Tests whether {@link EditionHint#getDate()} is the given date rounded down to the UTC day,
	 * i.e. whether it never is after the given date - and thus never in the future if the given
	 * date wasn't - at fixed instants of the day, especially in the afternoon (UTC).  
	 * Also tests whether the stored date passes the same validation as
	 * {@link EditionHint#startupDatabaseIntegrityTest()} applies to it.
	 * 
	 * Does not depend on the time of day at which the test is run: All dates are in the past. */
	@Test public final void testGetDate() {
		ArrayList<Identity> identities = addRandomIdentities(2);
		Identity source = identities.get(0);
		Identity target = identities.get(1);
		
		// Use 2014 because it neither is a leap year nor has a leap second
		Date expected = utc(2014, 12, 31,  0,  0,  0,   0);
		Date[] dates = {
			utc(2014, 12, 31,  0,  0,  0,   0),
			utc(2014, 12, 31,  0,  0,  0,   1),
			utc(2014, 12, 31, 11, 59, 59, 999),
			utc(2014, 12, 31, 12,  0,  0,   0),
			utc(2014, 12, 31, 15, 30,  0,   0),
			utc(2014, 12, 31, 23, 59, 59, 999)
		};
		
		for(Date date : dates) {
			Date dateBackup = (Date)date.clone();
			
			EditionHint h = EditionHint.constructSecure(
				mWebOfTrust, source, target, date, WebOfTrust.capacities[0], 100, 1);
			h.initializeTransient(mWebOfTrust);
			
			assertEquals(dateBackup, date);
			assertEquals("Date: " + date, expected, h.getDate());
			assertFalse(h.getDate().after(date));
			
			// startupDatabaseIntegrityTest() passes the stored date to constructSecure() and
			// expects it to be stored unchanged.
			EditionHint h2 = EditionHint.constructSecure(mWebOfTrust, source, target,
				h.getDate(), h.getSourceCapacity(), h.getSourceScore(), h.getEdition());
			h2.initializeTransient(mWebOfTrust);
			assertEquals(h.getDate(), h2.getDate());
			assertEquals(0, h.compareTo(h2));
			assertEquals(0, h.compareTo_ReferenceImplementation(h2));
		}
		
		// Day boundary: The next millisecond belongs to the next day.
		EditionHint h = EditionHint.constructSecure(mWebOfTrust, source, target,
			utc(2015, 1, 1, 0, 0, 0, 0), WebOfTrust.capacities[0], 100, 1);
		h.initializeTransient(mWebOfTrust);
		assertEquals(utc(2015, 1, 1, 0, 0, 0, 0), h.getDate());
	}

	/**
	 * Tests whether an {@link EditionHint} created at the current time, which is the date most
	 * callers pass, has a date which is not in the future, and whether it passes
	 * {@link EditionHint#startupDatabaseIntegrityTest()} and
	 * {@link WebOfTrust#verifyDatabaseIntegrity()}.
	 * 
	 * Regression test for the date of hints which were created between 12:00 and 24:00 UTC being
	 * rounded to the next day, i.e. into the future, which made the integrity test fail. Thus this
	 * test could only detect that bug when being run in the afternoon (UTC), {@link #testGetDate()}
	 * detects it at any time of day. */
	@Test public final void testStartupDatabaseIntegrityTest() throws Exception {
		// Restoring an OwnIdentity causes IdentityDownloaderSlow to store an EditionHint from the
		// OwnIdentity for itself with CurrentTimeUTC.get() as date, for the edition of the URI.
		FreenetURI insertURI = getRandomInsertURI().setSuggestedEdition(5);
		Date before = CurrentTimeUTC.get();
		OwnIdentity own = mWebOfTrust.restoreOwnIdentity(insertURI);
		Date after = CurrentTimeUTC.get();
		
		synchronized(mWebOfTrust) {
		synchronized(mWebOfTrust.getIdentityDownloaderController()) {
			EditionHint h = mWebOfTrust.getIdentityDownloaderController()
				.getIdentityDownloaderSlow().getEditionHintByID(new TrustID(own, own).toString());
			
			assertEquals(own.getNextEditionToFetch(), h.getEdition());
			
			Date date = h.getDate();
			assertFalse("Date in the future: " + date, date.after(after));
			assertFalse("Date after creation: " + date, date.after(before));
			assertTrue(before.getTime() - date.getTime() < DAYS.toMillis(1));
			
			h.startupDatabaseIntegrityTest();
		}}
		
		assertTrue(mWebOfTrust.verifyDatabaseIntegrity());
	}

	/**
	 * Tests that {@link EditionHint#startupDatabaseIntegrityTest()} accepts a hint whose edition
	 * is higher than the legacy {@link Identity#getLatestEditionHint()} of its target.
	 *
	 * Trust list imports store hints as {@link EditionHint} objects and do not update the legacy
	 * value anymore, so this is the normal case for any hint given by an Identity with a positive
	 * Score. */
	@Test public final void testStartupDatabaseIntegrityTest_HintAboveLegacyHint()
			throws Exception {

		OwnIdentity own = mWebOfTrust.createOwnIdentity(getRandomInsertURI(), "O", true, null);
		Identity target = mWebOfTrust.addIdentity(getRandomRequestURI().toString());
		mWebOfTrust.setTrust(own.getID(), target.getID(), (byte)100, "");

		final long edition = 10;

		synchronized(mWebOfTrust) {
		IdentityDownloaderController idc = mWebOfTrust.getIdentityDownloaderController();
		synchronized(idc) {
		synchronized(Persistent.transactionLock(mWebOfTrust.getDatabase())) {
			// Re-query the objects as setTrust() may have stored clones.
			OwnIdentity source = mWebOfTrust.getOwnIdentityByID(own.getID());
			Identity t = mWebOfTrust.getIdentityByID(target.getID());
			assertTrue(mWebOfTrust.getBestScore(source) > 0);
			assertTrue(t.getLatestEditionHint() < edition);

			EditionHint h = EditionHint.constructSecure(mWebOfTrust, source, t,
				CurrentTimeUTC.get(), WebOfTrust.OWN_IDENTITY_CAPACITY,
				WebOfTrust.OWN_IDENTITY_SCORE, edition);
			try {
				idc.storeNewEditionHintCommandWithoutCommit(h);
				Persistent.checkedCommit(mWebOfTrust.getDatabase(), this);
			} catch(RuntimeException | Error e) {
				Persistent.checkedRollback(mWebOfTrust.getDatabase(), this, e);
				throw e;
			}

			EditionHint stored = idc.getIdentityDownloaderSlow().getEditionHintByID(
				new TrustID(source, t).toString());
			assertEquals(edition, stored.getEdition());
			assertTrue(t.getLatestEditionHint() < edition);

			stored.startupDatabaseIntegrityTest();
		}}}

		assertTrue(mWebOfTrust.verifyDatabaseIntegrity());
	}

	/** Asserts that {@link EditionHint#constructSecure(WebOfTrust, Identity, Identity, Date, int,
	 *  int, long)} throws the given type of exception for the given arguments. */
	private void assertConstructSecureThrows(Class<? extends RuntimeException> expected,
			WebOfTrust wot, Identity source, Identity target, Date date, int capacity, int score,
			long edition) {
		
		try {
			EditionHint.constructSecure(wot, source, target, date, capacity, score, edition);
			fail("Should have thrown " + expected);
		} catch(RuntimeException e) {
			assertEquals(expected, e.getClass());
		}
	}

	/** Tests the parameter validation of
	 *  {@link EditionHint#constructSecure(WebOfTrust, Identity, Identity, Date, int, int, long)}. */
	@Test public final void testConstructSecure() throws MalformedURLException,
			InvalidParameterException {
		
		ArrayList<Identity> identities = addRandomIdentities(2);
		Identity source = identities.get(0);
		Identity target = identities.get(1);
		// Not createOwnIdentity(): See testStartupDatabaseIntegrityTest().
		OwnIdentity own = mWebOfTrust.restoreOwnIdentity(getRandomInsertURI());
		Date date = utc(2014, 12, 31, 15, 30, 0, 0);
		int capacity = WebOfTrust.capacities[0];
		
		// Valid arguments
		EditionHint.constructSecure(mWebOfTrust, source, target, date, capacity, 1, 0);
		
		assertConstructSecureThrows(NullPointerException.class,
			null, source, target, date, capacity, 1, 0);
		assertConstructSecureThrows(NullPointerException.class,
			mWebOfTrust, null, target, date, capacity, 1, 0);
		assertConstructSecureThrows(NullPointerException.class,
			mWebOfTrust, source, null, date, capacity, 1, 0);
		
		// Only OwnIdentitys may give hints for themselves.
		assertConstructSecureThrows(IllegalArgumentException.class,
			mWebOfTrust, source, source, date, capacity, 1, 0);
		EditionHint.constructSecure(mWebOfTrust, own, own, date, capacity, 1, 0);
		
		// Dates in the future are refused. A day ahead is in the future at any time of day.
		assertConstructSecureThrows(IllegalArgumentException.class,
			mWebOfTrust, source, target, new Date(CurrentTimeUTC.getInMillis() + DAYS.toMillis(1)),
			capacity, 1, 0);
		
		// Capacity must be in [MIN_CAPACITY, 100]
		assertConstructSecureThrows(IllegalArgumentException.class,
			mWebOfTrust, source, target, date, EditionHint.MIN_CAPACITY - 1, 1, 0);
		assertConstructSecureThrows(IllegalArgumentException.class,
			mWebOfTrust, source, target, date, 101, 1, 0);
		EditionHint.constructSecure(mWebOfTrust, source, target, date, EditionHint.MIN_CAPACITY,
			1, 0);
		EditionHint.constructSecure(mWebOfTrust, source, target, date, 100, 1, 0);
		
		// Any Score is valid.
		EditionHint.constructSecure(mWebOfTrust, source, target, date, capacity,
			Integer.MIN_VALUE, 0);
		EditionHint.constructSecure(mWebOfTrust, source, target, date, capacity,
			Integer.MAX_VALUE, 0);
		
		// Edition must be >= 0
		assertConstructSecureThrows(IllegalArgumentException.class,
			mWebOfTrust, source, target, date, capacity, 1, -1);
		EditionHint.constructSecure(mWebOfTrust, source, target, date, capacity, 1,
			Long.MAX_VALUE);
	}

	/** Tests the getters of {@link EditionHint} and the rounding of the Score. */
	@Test public final void testGetters() {
		ArrayList<Identity> identities = addRandomIdentities(2);
		Identity source = identities.get(0);
		Identity target = identities.get(1);
		Date date = utc(2014, 12, 31, 15, 30, 0, 0);
		
		EditionHint h = EditionHint.constructSecure(
			mWebOfTrust, source, target, date, WebOfTrust.capacities[1], 50, 123);
		h.initializeTransient(mWebOfTrust);
		
		assertEquals(source, h.getSourceIdentity());
		assertEquals(target, h.getTargetIdentity());
		assertEquals(source.getID(), h.getSourceIdentityID());
		assertEquals(target.getID(), h.getTargetIdentityID());
		assertEquals(new TrustID(source, target).toString(), h.getID());
		assertEquals(utc(2014, 12, 31, 0, 0, 0, 0), h.getDate());
		assertEquals(WebOfTrust.capacities[1], h.getSourceCapacity());
		assertEquals(1, h.getSourceScore());
		assertEquals(123, h.getEdition());
		assertEquals(target.getRequestURI().setSuggestedEdition(123).sskForUSK(), h.getURI());
		assertTrue(h.toString().contains(h.getID()));
		
		// Date is mutable so getDate() must return a copy.
		h.getDate().setTime(0);
		assertEquals(utc(2014, 12, 31, 0, 0, 0, 0), h.getDate());
		
		// The Score is rounded to -1 if it is negative, to 1 otherwise.
		int[] scores    = { Integer.MIN_VALUE, -100, -1, 0, 1, 100, Integer.MAX_VALUE };
		int[] expected  = { -1,                  -1, -1, 1, 1,   1,                 1 };
		for(int i = 0; i < scores.length; ++i) {
			h = EditionHint.constructSecure(
				mWebOfTrust, source, target, date, WebOfTrust.capacities[1], scores[i], 123);
			h.initializeTransient(mWebOfTrust);
			assertEquals("Score: " + scores[i], expected[i], h.getSourceScore());
		}
	}

	/** Tests whether {@link EditionHint#constructInsecure(WebOfTrust, Identity, Identity, Date,
	 *  int, int, long)} yields the same as constructSecure() for valid arguments. */
	@Test public final void testConstructInsecure() {
		ArrayList<Identity> identities = addRandomIdentities(2);
		Identity source = identities.get(0);
		Identity target = identities.get(1);
		Date date = utc(2014, 12, 31, 15, 30, 0, 0);
		
		EditionHint secure = EditionHint.constructSecure(
			mWebOfTrust, source, target, date, WebOfTrust.capacities[2], -5, 7);
		EditionHint insecure = EditionHint.constructInsecure(
			mWebOfTrust, source, target, date, WebOfTrust.capacities[2], -5, 7);
		secure.initializeTransient(mWebOfTrust);
		insecure.initializeTransient(mWebOfTrust);
		
		assertEquals(secure.getID(), insecure.getID());
		assertEquals(secure.getDate(), insecure.getDate());
		assertEquals(secure.getSourceCapacity(), insecure.getSourceCapacity());
		assertEquals(secure.getSourceScore(), insecure.getSourceScore());
		assertEquals(secure.getEdition(), insecure.getEdition());
		assertEquals(0, secure.compareTo(insecure));
		assertEquals(0, secure.compareTo_ReferenceImplementation(insecure));
	}

	@Override
	protected WebOfTrust getWebOfTrust() {
		return mWebOfTrust;
	}

}
