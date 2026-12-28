/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertArrayEquals;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import plugins.WebOfTrust.QueryInventory.Entry;
import plugins.WebOfTrust.QueryInventory.Frequency;
import plugins.WebOfTrust.QueryInventory.Parameters;
import plugins.WebOfTrust.Trust.TrustID;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.database.h2.H2Database;

/**
 * This is NOT an actual unit test: It compares the speed and the file size of {@link Db4oDatabase}
 * and {@link H2Database} with the {@link DatabaseGraph}, which is as large as the one of a real
 * node: Filling the database, the frequent queries of the {@link QueryInventory}, small commits,
 * and imports of trust lists.
 *
 * It is excluded from the test suite by build.gradle (class name contains "Benchmark"). Run it
 * with assertions disabled on the test classpath, and with a directory on the disk instead of a
 * RAM disk, because commits wait for the disk:
 * <code>java -da -Xmx1g -Djava.io.tmpdir=... --add-opens java.base/java.lang=ALL-UNNAMED -cp ...
 * org.junit.runner.JUnitCore plugins.WebOfTrust.DatabaseBenchmark</code>
 *
 * System properties:
 * - wot.bench.identities: default {@link DatabaseGraph#REAL_IDENTITIES}.
 * - wot.bench.databases: "db4o" or "H2" to only measure one of them. */
public final class DatabaseBenchmark {

	private static final int IDENTITIES
		= Integer.getInteger("wot.bench.identities", DatabaseGraph.REAL_IDENTITIES);

	/** Each query is executed for this many different identities, unless that takes longer than
	 *  {@link #MAX_NANOS_PER_QUERY}. */
	private static final int PARAMETERS = 200;

	private static final long MAX_NANOS_PER_QUERY = 250 * 1000 * 1000;

	private static final int SMALL_COMMITS = 30;

	private static final int IMPORTS = 10;

	private static final int TRUSTS_PER_IMPORT = 500;

	private static final String[] DATABASES
		= System.getProperty("wot.bench.databases", "db4o,H2").split(",");

	@Rule public final TemporaryFolder mFolder = new TemporaryFolder();

	/** Key = what was measured, value = the results of {@link #DATABASES}. */
	private final Map<String, double[]> mResults = new LinkedHashMap<String, double[]>();

	/** Key = query, value = how many rows were returned for each of the {@link #PARAMETERS}, to
	 *  check that both databases did the same work. */
	private final Map<String, int[]> mRows = new HashMap<String, int[]>();

	/** Index in {@link #DATABASES} */
	private int mCurrent;

	private Database mDB;

	@Test public void benchmark() throws Exception {
		for(mCurrent = 0; mCurrent < DATABASES.length; ++mCurrent)
			benchmarkCurrentDatabase();

		System.out.format("%n%-88s", "");
		for(String database : DATABASES)
			System.out.format(" %12s", database);
		for(Map.Entry<String, double[]> result : mResults.entrySet()) {
			System.out.format("%n%-88s", result.getKey());
			for(double value : result.getValue())
				System.out.format(" %12.3f", value);
		}
		System.out.println();
	}

	private void benchmarkCurrentDatabase() throws Exception {
		final File directory = mFolder.newFolder();
		// The graph must not be the same for both, because its objects belong to a database.
		final DatabaseGraph graph = new DatabaseGraph(IDENTITIES);

		long start = System.nanoTime();
		open(directory);
		recordTime("Creating the database, ms", start, 1);
		start = System.nanoTime();
		graph.store(mDB);
		recordTime("Filling the database, ms", start, 1);
		record("File size when filled, MB", getSize(directory));
		start = System.nanoTime();
		mDB.close();
		recordTime("Closing, ms", start, 1);
		record("File size when closed, MB", getSize(directory));

		start = System.nanoTime();
		open(directory);
		recordTime("Opening again, ms", start, 1);
		benchmarkQueries(graph);
		benchmarkSmallCommits(graph);
		benchmarkImports(graph);
		record("File size after the imports, MB", getSize(directory));
		mDB.close();
		record("File size after the imports when closed, MB", getSize(directory));
	}

	private void open(File directory) {
		switch(DATABASES[mCurrent]) {
			case "db4o":
				mDB = Db4oDatabaseContractTest.open(new File(directory, "test.db4o"));
				break;
			case "H2":
				mDB = H2DatabaseContractTest.open(directory);
				break;
			default:
				throw new IllegalArgumentException(DATABASES[mCurrent]);
		}
	}

	private void benchmarkQueries(DatabaseGraph graph) {
		final Random random = new Random(1);
		final OwnIdentity own = load(graph.own);
		final SubscriptionManager.Subscription<?> subscription = load(graph.subscription);
		final List<Parameters> parameters = new ArrayList<Parameters>(PARAMETERS);
		for(int i = 0; i < PARAMETERS; ++i) {
			// The square prefers the popular identities, as in an import.
			final int truster = (int)(IDENTITIES * Math.pow(random.nextDouble(), 2));
			final int trustee = random.nextInt(IDENTITIES);
			parameters.add(new Parameters(mDB, own, load(graph.identities.get(truster)),
				load(graph.identities.get(trustee)), subscription));
		}

		final Map<String, Integer> queriesOfLocation = new HashMap<String, Integer>();
		for(Entry entry : QueryInventory.ENTRIES) {
			final int number = queriesOfLocation.merge(entry.location, 1, Integer::sum);
			if(entry.frequency.compareTo(Frequency.PER_REQUEST) <= 0)
				benchmarkQuery(entry, entry.location + " " + number, parameters);
		}
		mDB.commit();
	}

	private void benchmarkQuery(Entry entry, String name, List<Parameters> parameters) {
		// The first execution also measures compiling the query, and loading from the disk.
		List<Object> result = getRows(entry, parameters.get(0));

		final int[] rows = new int[parameters.size()];
		long nanos = 0;
		int runs = 0;
		do {
			// If a table was not changed then H2 returns the previous result of the same query.
			if(!result.isEmpty())
				mDB.store(result.get(0));

			final long start = System.nanoTime();
			result = getRows(entry, parameters.get(runs));
			nanos += System.nanoTime() - start;
			rows[runs++] = result.size();
		} while(runs < rows.length && nanos < MAX_NANOS_PER_QUERY);
		record(name + ", " + entry.frequency + ", ms", nanos / 1e6 / runs);

		final int[] otherRows = mRows.put(name, Arrays.copyOf(rows, runs));
		if(otherRows != null) {
			final int common = Math.min(runs, otherRows.length);
			assertArrayEquals("Rows of " + name, Arrays.copyOf(otherRows, common),
				Arrays.copyOf(rows, common));
		}
	}

	private static List<Object> getRows(Entry entry, Parameters parameters) {
		return entry.query.build(parameters).<Object>execute().toList();
	}

	/** As when the state of the download of an identity changes. */
	private void benchmarkSmallCommits(DatabaseGraph graph) {
		final List<Identity> identities = new ArrayList<Identity>(SMALL_COMMITS);
		for(int i = 0; i < SMALL_COMMITS; ++i)
			identities.add(load(graph.identities.get(i)));

		final long start = System.nanoTime();
		for(Identity identity : identities) {
			PersistentObjects.set(identity, "mCurrentEditionFetchState",
				Identity.FetchState.ParsingFailed);
			mDB.store(identity);
			mDB.commit();
		}
		recordTime("Commit of a changed identity, ms", start, identities.size());
	}

	/** Imports trust lists in which the value of each trust is different. Does the same queries as
	 *  {@link XMLTransformer}, and reads what is needed for the Scores of the trustees. */
	private void benchmarkImports(DatabaseGraph graph) {
		long start = System.nanoTime();
		long nanosForCommits = 0;
		for(int i = 0; i < IMPORTS; ++i) {
			final Identity truster = load(graph.identities.get(i));
			// Not all have this many, but the queries for the missing ones are needed as well.
			final List<String> trustees = getTrusteeIDs(truster);
			for(String trusteeID : trustees)
				importTrust(truster, trusteeID);
			PersistentObjects.set(truster, "mCurrentEditionFetchState",
				Identity.FetchState.Fetched);
			mDB.store(truster);

			final long commitStart = System.nanoTime();
			mDB.commit();
			nanosForCommits += System.nanoTime() - commitStart;
		}
		recordTime("Import of up to " + TRUSTS_PER_IMPORT + " changed trusts, ms", start, IMPORTS);
		record("Commit of such an import, ms", nanosForCommits / 1e6 / IMPORTS);
	}

	private List<String> getTrusteeIDs(Identity truster) {
		final Query query = mDB.query();
		query.constrain(Trust.class);
		query.descend("mTruster").constrain(truster).identity();
		final List<String> result = new ArrayList<String>();
		for(ObjectSet<Trust> trusts = query.execute(); trusts.hasNext(); ) {
			final String trustID = (String)PersistentObjects.get(trusts.next(), "mID");
			result.add(trustID.substring(trustID.indexOf('@') + 1));
		}
		// The order of the results is not the same for both databases.
		Collections.sort(result);
		return result.subList(0, Math.min(result.size(), TRUSTS_PER_IMPORT));
	}

	private void importTrust(Identity truster, String trusteeID) {
		final Identity trustee = getByID(Identity.class, trusteeID);
		final Trust trust = getByID(Trust.class, new TrustID(truster, trustee).toString());
		final byte oldValue = (Byte)PersistentObjects.get(trust, "mValue");
		PersistentObjects.set(trust, "mValue", (byte)(oldValue > 0 ? oldValue - 1 : oldValue + 1));
		PersistentObjects.set(trust, "mTrusterTrustListEdition", 8L);
		mDB.store(trust);

		for(Class<?> type : new Class<?>[] { Trust.class, Score.class }) {
			final Query query = mDB.query();
			query.constrain(type);
			query.descend("mTrustee").constrain(trustee).identity();
			for(ObjectSet<Persistent> found = query.execute(); found.hasNext(); ) {
				final Persistent object = found.next();
				if(object instanceof Score) {
					PersistentObjects.set(object, "mValue",
						(Integer)PersistentObjects.get(object, "mValue") + 1);
					mDB.store(object);
				}
			}
		}
	}

	/** @return The same object of {@link #mDB}. */
	@SuppressWarnings("unchecked")
	private <T extends Persistent> T load(T object) {
		final T result = (T)getByID(object.getClass(), object.getID());
		mDB.activate(result, 2); // Includes the client of a subscription
		return result;
	}

	private <T extends Persistent> T getByID(Class<T> type, String id) {
		final Query query = mDB.query();
		query.constrain(type);
		query.descend("mID").constrain(id);
		return PersistentObjects.initialize(type.cast(query.execute().next()));
	}

	private void recordTime(String name, long start, int runs) {
		record(name, (System.nanoTime() - start) / 1e6 / runs);
	}

	private void record(String name, double value) {
		mResults.computeIfAbsent(name, n -> new double[DATABASES.length])[mCurrent] = value;
		// Printed at once because the whole benchmark can take minutes
		System.out.format("%s: %s: %.3f%n", DATABASES[mCurrent], name, value);
	}

	private static double getSize(File directory) {
		long result = 0;
		for(File file : directory.listFiles())
			result += file.length();
		return result / 1e6;
	}

}
