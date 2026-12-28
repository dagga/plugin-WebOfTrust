/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import plugins.WebOfTrust.QueryInventory.Entry;
import plugins.WebOfTrust.QueryInventory.Parameters;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.database.h2.H2Database;
import plugins.WebOfTrust.database.h2.H2QueryPlans;

/**
 * Checks that {@link H2Database} uses the right index for each query of the {@link QueryInventory}.
 *
 * H2 guesses how many rows a condition matches, and chooses the index accordingly. A wrong guess
 * does not change the result, but a query can become more than 100 times slower on a real node, and
 * only there: With the few objects of a normal test each index is fast.
 *
 * H2 can choose a different index when the table grew. A statement can also be prepared before
 * that, and be used for as long as the database is open. So this is tested for a database which is
 * almost empty, for one with content before and after it is opened again, and for statements which
 * were prepared before the content was stored. */
public final class H2QueryPlanTest {

	/** The plans are the same with the 21,148 identities of a real node, which take minutes. To
	 *  check that: -Dwot.test.identities=21148, with a directory for temporary files on the disk,
	 *  because each of the databases needs about 600 MB. */
	private static final int IDENTITIES = Integer.getInteger("wot.test.identities", 1000);

	/** The access to a table in a plan: Its name, the index, and the condition if there is one. */
	private static final Pattern TABLE_ACCESS = Pattern.compile(
		"\"PUBLIC\"\\.\"(\\w+)\"(?: \"\\w+\")?\\s+/\\* PUBLIC\\.([\\w.]+)(: .*?)? \\*/",
		Pattern.DOTALL);

	@Rule public final TemporaryFolder mFolder = new TemporaryFolder();

	private final DatabaseGraph mGraph = new DatabaseGraph(IDENTITIES);

	private H2Database mDB;

	private H2QueryPlans mPlans;

	/** Stores the objects which are values in the queries. */
	@Before public void setUp() throws SQLException {
		open();
		mDB.store(mGraph.own);
		mDB.store(mGraph.getPopularIdentity());
		mDB.store(mGraph.getUnpopularIdentity());
		mDB.store(mGraph.client);
		mDB.store(mGraph.subscription);
		mDB.commit();
	}

	private void open() throws SQLException {
		mDB = H2DatabaseContractTest.open(mFolder.getRoot());
		final File file = mFolder.getRoot().listFiles(
			(directory, name) -> name.endsWith(H2Database.FILE_EXTENSION))[0];
		mPlans = new H2QueryPlans(file);
	}

	@After public void close() {
		mPlans.close();
		mDB.close();
	}

	@Test public void testAlmostEmptyDatabase() throws SQLException {
		assertGoodPlans(prepareExplain());
	}

	@Test public void testDatabaseWithContent() throws SQLException {
		mGraph.store(mDB);
		assertGoodPlans(prepareExplain());

		close();
		open();
		assertGoodPlans(prepareExplain());
	}

	@Test public void testStatementsPreparedBeforeContentIsStored() throws SQLException {
		final Map<PreparedStatement, Entry> statements = prepareExplain();
		mGraph.store(mDB);
		assertGoodPlans(statements);
	}

	/** Prepares EXPLAIN for the SQL of each query. */
	private Map<PreparedStatement, Entry> prepareExplain() throws SQLException {
		final Parameters parameters = new Parameters(mDB, load(mGraph.own),
			load(mGraph.getPopularIdentity()), load(mGraph.getUnpopularIdentity()),
			load(mGraph.subscription));
		final Map<PreparedStatement, Entry> result
			= new LinkedHashMap<PreparedStatement, Entry>();
		for(Entry entry : QueryInventory.ENTRIES) {
			for(String sql : mPlans.getSQL(entry.query.build(parameters)))
				result.put(mPlans.prepareExplain(sql), entry);
		}
		return result;
	}

	/** The objects of the graph can belong to a database which was closed.
	 *
	 * @return The same object of {@link #mDB}. */
	@SuppressWarnings("unchecked")
	private <T extends Persistent> T load(T object) {
		final Query query = mDB.query();
		query.constrain(object.getClass());
		query.descend("mID").constrain(object.getID());
		final T result = (T)PersistentObjects.initialize((Persistent)query.execute().next());
		mDB.activate(result, 2); // Includes the client of the subscription
		return result;
	}

	private static void assertGoodPlans(Map<PreparedStatement, Entry> statements)
			throws SQLException {
		
		final List<String> bad = new ArrayList<String>();
		for(Map.Entry<PreparedStatement, Entry> statement : statements.entrySet()) {
			final Entry entry = statement.getValue();
			final String plan = H2QueryPlans.getPlan(statement.getKey());
			if(!isGoodPlan(plan, entry.index)) {
				bad.add(entry.location + ", " + entry.frequency + ", expected index: "
					+ entry.index + "\n" + plan);
			}
		}
		assertEquals("Queries with a bad plan", "", String.join("\n\n", bad));
	}

	private static boolean isGoodPlan(String plan, String expectedIndex) {
		final boolean mayReadAll = expectedIndex == QueryInventory.ALL_ROWS
			|| expectedIndex == QueryInventory.FULL_SCAN;
		final Matcher access = TABLE_ACCESS.matcher(plan);
		int accesses = 0;
		while(access.find()) {
			final boolean isReferredTable = ++accesses > 1;
			// Reading the whole referred table for each row would be quadratic.
			if(access.group(3) == null && (isReferredTable || !mayReadAll)
					&& expectedIndex != QueryInventory.ALL_ROWS)
				return false;
			if(!isReferredTable && !mayReadAll
					&& !isIndexOf(access.group(2), access.group(1), expectedIndex))
				return false;
		}
		assertEquals("Tables in " + plan, plan.split("\"PUBLIC\"\\.", -1).length - 1, accesses);
		return true;
	}

	/** @param expected See {@link Entry#index}. */
	private static boolean isIndexOf(String index, String table, String expected) {
		if(expected == QueryInventory.CLASS)
			return index.equals("INDEX_" + table + "_OBJECT_CLASS");
		for(String field : expected.split(" or ")) {
			// The names of the columns are in upper case, with underscores between the words.
			final String name = ("INDEX_" + table + "_" + field.substring(1)).replace("_", "");
			if(index.replace("_", "").equals(name.toUpperCase(Locale.ROOT)))
				return true;
		}
		return false;
	}

}
