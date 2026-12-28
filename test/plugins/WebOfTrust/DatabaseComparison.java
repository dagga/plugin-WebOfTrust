/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;

/**
 * Compares the content of two databases, one of which was copied from the other one by
 * {@link DatabaseMigration}. Independent of the code which copies: It only uses the interface
 * {@link Database} and reflection. Only holds a few objects in memory at once.
 */
public final class DatabaseComparison {

	private final Database mExpected;

	private final Database mActual;

	private DatabaseComparison(Database expected, Database actual) {
		mExpected = expected;
		mActual = actual;
	}

	/**
	 * Fails if there is a difference in the objects, the values of their fields, their IDs or the
	 * order in which queries return them.
	 * @return The number of objects.
	 */
	public static int assertSameContent(Database expected, Database actual) throws Exception {
		final DatabaseComparison comparison = new DatabaseComparison(expected, actual);
		int objectCount = 0;
		for(Class<? extends Persistent> clazz : PersistentClasses.CLASSES) {
			if(clazz == Persistent.class) // WebOfTrust never relies on the order of all objects
				continue;
			final int count = comparison.compareQuery(clazz);
			if(clazz.getSuperclass() == Persistent.class) // Otherwise they are counted already
				objectCount += count;
		}
		final int expectedCount = comparison.query(expected, Persistent.class, null, null).size();
		assertEquals(expectedCount, objectCount);
		assertEquals(expectedCount, comparison.query(actual, Persistent.class, null, null).size());
		return objectCount;
	}

	/** Compares the results of queries for the objects which refer to each {@link Identity}. */
	public static void assertSameReferences(Database expected, Database actual) throws Exception {
		final DatabaseComparison comparison = new DatabaseComparison(expected, actual);
		final Iterator<Identity> actualIdentities = comparison.query(actual, Identity.class, null, null).iterator();
		for(Identity identity : comparison.query(expected, Identity.class, null, null)) {
			final Identity actualIdentity = actualIdentities.next();
			comparison.compareReferences(Trust.class, "mTruster", identity, actualIdentity);
			comparison.compareReferences(Trust.class, "mTrustee", identity, actualIdentity);
			comparison.compareReferences(Score.class, "mTrustee", identity, actualIdentity);
		}
	}

	private void compareReferences(Class<?> clazz, String field, Identity expected, Identity actual) {
		assertEquals(clazz + " " + field, getIDs(mExpected, query(mExpected, clazz, field, expected)),
			getIDs(mActual, query(mActual, clazz, field, actual)));
	}

	private static List<Long> getIDs(Database database, ObjectSet<?> objects) {
		final List<Long> result = new ArrayList<Long>();
		for(Object object : objects)
			result.add(database.getID(object));
		return result;
	}

	private <T> ObjectSet<T> query(Database database, Class<T> clazz, String field, Object value) {
		final Query query = database.query();
		query.constrain(clazz);
		if(field != null)
			query.descend(field).constrain(value).identity();
		return query.execute();
	}

	private int compareQuery(Class<?> clazz) throws Exception {
		final ObjectSet<?> expectedObjects = query(mExpected, clazz, null, null);
		final ObjectSet<?> actualObjects = query(mActual, clazz, null, null);
		assertEquals("Number of objects of " + clazz, expectedObjects.size(), actualObjects.size());
		final Iterator<?> actual = actualObjects.iterator();
		for(Object expected : expectedObjects)
			compareObjects(expected, actual.next());
		assertFalse(actual.hasNext());
		return expectedObjects.size();
	}

	private void compareObjects(Object expected, Object actual) throws Exception {
		final long id = mExpected.getID(expected);
		assertTrue(id != 0);
		assertEquals("Order of " + expected.getClass(), id, mActual.getID(actual));
		assertSame(expected.getClass(), actual.getClass());

		mExpected.activate(expected, 1);
		mActual.activate(actual, 1);
		for(Class<?> clazz = expected.getClass(); clazz != Object.class; clazz = clazz.getSuperclass()) {
			for(Field field : clazz.getDeclaredFields()) {
				if(Modifier.isStatic(field.getModifiers()) || Modifier.isTransient(field.getModifiers()))
					continue;
				field.setAccessible(true);
				final String name = clazz.getSimpleName() + "." + field.getName() + " of object " + id;
				final Object expectedValue = field.get(expected);
				final Object actualValue = field.get(actual);
				// 3 is needed for the content of a HashMap of db4o.
				if(expectedValue instanceof Collection || expectedValue instanceof Map) {
					mExpected.activate(expectedValue, 3);
					mActual.activate(actualValue, 3);
				}
				compareValues(name, expectedValue, actualValue);
			}
		}
	}

	private void compareValues(String name, Object expected, Object actual) {
		if(expected == null || actual == null) {
			assertSame(name, expected, actual);
			return;
		}

		assertSame(name, expected.getClass(), actual.getClass());
		if(expected instanceof Persistent)
			assertEquals(name, mExpected.getID(expected), mActual.getID(actual));
		else if(expected.getClass().isArray()) {
			final int length = Array.getLength(expected);
			assertEquals(name, length, Array.getLength(actual));
			for(int i = 0; i < length; ++i)
				compareValues(name, Array.get(expected, i), Array.get(actual, i));
		} else
			assertEquals(name, expected, actual); // Also for ArrayList<String> and HashMap<String, ?>
	}

}
