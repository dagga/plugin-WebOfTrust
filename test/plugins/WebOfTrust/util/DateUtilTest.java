/* This code is part of WoT, a plugin for Freenet. It is distributed 
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.util;

import static java.lang.Math.abs;
import static java.lang.String.format;
import static java.util.Calendar.DAY_OF_MONTH;
import static java.util.Calendar.MILLISECOND;
import static java.util.Calendar.MONTH;
import static java.util.Calendar.YEAR;
import static java.util.concurrent.TimeUnit.DAYS;
import static org.junit.Assert.*;

import java.util.Date;
import java.util.GregorianCalendar;
import java.util.TimeZone;

import org.junit.Test;

import plugins.WebOfTrust.AbstractJUnit4BaseTest;
import plugins.WebOfTrust.WebOfTrust;
import freenet.support.TimeUtil;

/** Tests {@link DateUtil}.  */
public final class DateUtilTest extends AbstractJUnit4BaseTest {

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
	 * Asserts that {@link DateUtil#roundDownToDay(Date)} returns the expected Date for the given
	 * one, as a different object, and does not modify the given one. */
	private static void assertRoundDownToDay(Date expected, Date notRounded) {
		Date notRoundedBackup = (Date) notRounded.clone();
		
		Date rounded = DateUtil.roundDownToDay(notRounded);
		
		// Date is mutable so we must check for re-use / bogus modifications of the original
		assertNotSame(notRounded, rounded);
		assertEquals(notRoundedBackup, notRounded);
		
		assertEquals("Rounding " + notRounded.getTime(), expected, rounded);
	}

	/**
	 * Tests {@link DateUtil#roundDownToDay(Date)} at fixed instants of the day, especially in the
	 * afternoon (UTC), and at day, month, year and leap day boundaries. */
	private static void testRoundDownToDayAtFixedInstants() {
		// Use 2014 because it neither is a leap year nor has a leap second
		Date day = utc(2014, 12, 31, 0, 0, 0, 0);
		assertRoundDownToDay(day, utc(2014, 12, 31,  0,  0,  0,   0));
		assertRoundDownToDay(day, utc(2014, 12, 31,  0,  0,  0,   1));
		assertRoundDownToDay(day, utc(2014, 12, 31, 11, 59, 59, 999));
		assertRoundDownToDay(day, utc(2014, 12, 31, 12,  0,  0,   0));
		assertRoundDownToDay(day, utc(2014, 12, 31, 12,  0,  0,   1));
		assertRoundDownToDay(day, utc(2014, 12, 31, 23, 59, 59, 999));
		
		// Year boundary
		assertRoundDownToDay(utc(2015,  1,  1,  0,  0,  0,   0), utc(2015, 1, 1, 0, 0, 0, 0));
		assertRoundDownToDay(utc(2015,  1,  1,  0,  0,  0,   0), utc(2015, 1, 1, 0, 0, 0, 1));
		
		// Month boundary
		assertRoundDownToDay(utc(2014,  6, 30,  0,  0,  0,   0), utc(2014, 6, 30, 23, 59, 59, 999));
		assertRoundDownToDay(utc(2014,  7,  1,  0,  0,  0,   0), utc(2014, 7,  1,  0,  0,  0,   0));
		
		// Leap day
		assertRoundDownToDay(utc(2016,  2, 29,  0,  0,  0,   0), utc(2016, 2, 29, 23, 59, 59, 999));
		assertRoundDownToDay(utc(2016,  3,  1,  0,  0,  0,   0), utc(2016, 3,  1,  0,  0,  0,   0));
		
		// Epoch, and before it: Negative milliseconds
		assertRoundDownToDay(new Date(0), new Date(0));
		assertRoundDownToDay(new Date(0), new Date(DAYS.toMillis(1) - 1));
		assertRoundDownToDay(new Date(-DAYS.toMillis(1)), new Date(-1));
		assertRoundDownToDay(new Date(-DAYS.toMillis(1)), utc(1969, 12, 31, 18, 0, 0, 0));
	}

	/** Tests {@link DateUtil#roundDownToDay(Date)} */
	@Test public final void testRoundDownToDay() {
		// Step 1: Test fixed instants.
		
		testRoundDownToDayAtFixedInstants();
		
		// Step 2: Test whether the default TimeZone of the JVM is ignored: Rounding must happen to
		// the UTC day. Use zones with large offsets in both directions and a non-integer one.
		
		TimeZone defaultTimeZone = TimeZone.getDefault();
		try {
			for(String id : new String[] {
					"Pacific/Kiritimati" /* UTC+14 */,
					"Pacific/Pago_Pago" /* UTC-11 */,
					"Asia/Kolkata" /* UTC+5:30 */,
					"Europe/Paris" }) {
				
				TimeZone.setDefault(TimeZone.getTimeZone(id));
				testRoundDownToDayAtFixedInstants();
			}
		} finally {
			TimeZone.setDefault(defaultTimeZone);
		}
		
		// Step 3: Test with random Dates
		
		for(int i = 0; i < 10000; ++i) {
			Date notRounded = new Date(abs(mRandom.nextLong()));
			Date rounded = DateUtil.roundDownToDay(notRounded);
			
			assertNotSame(notRounded, rounded);
			assertEquals(TimeUtil.setTimeToZero(notRounded), rounded);
			assertEquals(0, rounded.getTime() % DAYS.toMillis(1));
			
			long distance = notRounded.getTime() - rounded.getTime();
			assertTrue(distance >= 0);
			assertTrue(distance < DAYS.toMillis(1));
		}
	}

	/** Tests {@link DateUtil#toStringYYYYMMDD(Date)}. */
	@Test public final void testToStringYYYYMMDD() {
		GregorianCalendar c = new GregorianCalendar(TimeZone.getTimeZone("UTC"));
		for(int i = 0; i < 10000; ++i) { 
			Date date = new Date(abs(mRandom.nextLong()));
			c.setTime(date);
			String expected
				= format("%04d%02d%02d",
					c.get(YEAR),
					c.get(MONTH) + 1 /* 0-based! */,
					c.get(DAY_OF_MONTH));
			
			String actual = DateUtil.toStringYYYYMMDD(date);
			
			assertEquals(expected, actual);
		}
	}

	/** Tests {@link DateUtil#waitUntilCurrentTimeUTCIsAfter(Date)}. */
	@Test public final void testWaitUntilCurrentTimeUTCIsAfter() throws InterruptedException {
		// A Date in the past must return at once.
		Date past = new Date(CurrentTimeUTC.getInMillis() - DAYS.toMillis(1));
		DateUtil.waitUntilCurrentTimeUTCIsAfter(past);
		assertTrue(CurrentTimeUTC.get().after(past));
		
		// The current time and a Date in the near future must cause waiting until the time is
		// strictly after the Date.
		for(long offset : new long[] { 0, 1, 50 }) {
			Date future = new Date(CurrentTimeUTC.getInMillis() + offset);
			DateUtil.waitUntilCurrentTimeUTCIsAfter(future);
			assertTrue(CurrentTimeUTC.get().after(future));
			assertTrue(CurrentTimeUTC.getInMillis() > future.getTime());
		}
	}

	@Override protected final WebOfTrust getWebOfTrust() {
		return null;
	}

}
