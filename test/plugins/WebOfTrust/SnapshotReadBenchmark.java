/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.tnr.IdentityXml;
import plugins.WebOfTrust.tnr.fcp.FcpHarness;
import freenet.clients.fcp.FCPPluginMessage;
import freenet.support.SimpleFieldSet;

/**
 * This is NOT an actual unit test: It measures how long FCP requests which only read take, with and
 * without an import of trust lists at the same time, with the {@link DatabaseGraph}, which is as
 * large as the one of a real node. See {@link WebOfTrust#read(WebOfTrustQueries.Reader)}.
 *
 * It is excluded from the test suite by build.gradle (class name contains "Benchmark"). Run it like
 * the {@link DatabaseBenchmark}, also with -Dis_WOT_unit_test=true. It takes about two minutes. */
public final class SnapshotReadBenchmark {

	private static final long NANOS_PER_MEASUREMENT = 3L * 1000 * 1000 * 1000;

	/** So the requests are distributed over the duration of the imports. */
	private static final int MILLIS_BETWEEN_REQUESTS = 5;

	private static final int CHANGES_PER_IMPORT = 5;

	@Rule public final TemporaryFolder mFolder = new TemporaryFolder();

	private WebOfTrust mWoT;

	private DatabaseGraph mGraph;

	/** Edition of the next import. */
	private int mEdition = 5000;

	@Test public void benchmark() throws Exception {
		mWoT = new WebOfTrust(new File(mFolder.getRoot(), "WebOfTrust.db4o").toString());
		mGraph = new DatabaseGraph(DatabaseGraph.REAL_IDENTITIES);
		mGraph.store(mWoT.getDatabase());
		mWoT.verifyAndCorrectStoredScores(); // The ones of the graph are random.
		System.out.println(mWoT.getDatabase().getClass().getSimpleName() + ", assertions: "
			+ WebOfTrust.class.desiredAssertionStatus() + ", " + mWoT.getAllIdentities().size()
			+ " identities, " + mWoT.getAllTrusts().size() + " trusts, "
			+ mWoT.getAllScores().size() + " Scores");

		String own = mGraph.own.getID();
		String[][] requests = {
			{ "Message", "GetOwnIdentities" },
			{ "Message", "GetIdentity", "Truster", own, "Identity",
				mGraph.getUnpopularIdentity().getID() },
			{ "Message", "GetIdentitiesByScore", "Truster", own, "Selection", "+", "Context", "",
				"WantTrustValues", "true" } };
		for(String[] request : requests) // Lets the JIT compile it.
			measure(request);
		// One of the first imports changes many Scores, which takes about 20 seconds.
		System.out.println("  meanwhile " + importInBackground(() -> measureAlternately(requests)));

		for(String[] request : requests)
			System.out.println(request[1] + " without import: " + measure(request));
		System.out.println("No requests: "
			+ importInBackground(() -> Thread.sleep(NANOS_PER_MEASUREMENT / 1000 / 1000)));
		for(String[] request : requests) {
			String imports = importInBackground(
				() -> System.out.println(request[1] + " with imports: " + measure(request)));
			System.out.println("  meanwhile " + imports);
		}
		mWoT.terminate();
	}

	private interface Task {
		void run() throws Exception;
	}

	/** Imports trust lists, one after the other, until the task is finished. */
	private String importInBackground(Task task) throws Exception {
		AtomicBoolean stop = new AtomicBoolean();
		AtomicInteger next = new AtomicInteger(mEdition);
		List<Long> nanos = new ArrayList<Long>();
		Thread thread = new Thread(() -> {
			try {
				while(!stop.get()) {
					nanos.add(importEdition(next.getAndIncrement()));
				}
			} catch(Exception e) {
				throw new RuntimeException(e);
			}
		});
		thread.start();
		task.run();
		stop.set(true);
		thread.join();
		mEdition = next.get();
		return "imports: " + format(nanos);
	}

	/** @return The duration in nanoseconds. */
	private long importEdition(int edition) throws Exception {
		// The first ones give thousands of trusts, which is not typical.
		Identity truster = mGraph.identities.get(1000 + edition % 1000);
		String uri = truster.getRequestURI().toString();
		IdentityXml xml = getTrustList(truster, edition);
		long start = System.nanoTime();
		xml.importAs(mWoT, uri, edition);
		return System.nanoTime() - start;
	}

	private void measureAlternately(String[][] requests) throws Exception {
		Map<String, List<Long>> nanos = new LinkedHashMap<String, List<Long>>();
		for(String[] request : requests)
			nanos.put(request[1], new ArrayList<Long>());
		long end = System.nanoTime() + 7 * NANOS_PER_MEASUREMENT;
		while(System.nanoTime() < end) {
			for(String[] request : requests)
				nanos.get(request[1]).add(execute(request));
		}
		for(Map.Entry<String, List<Long>> entry : nanos.entrySet())
			System.out.println("Alternately, " + entry.getKey() + ": " + format(entry.getValue()));
	}

	/** @return The current trust list of the identity with a few changed values, as is typical. */
	private IdentityXml getTrustList(Identity truster, int edition) throws Exception {
		Random random = new Random(edition);
		IdentityXml result = new IdentityXml("nickname", true);
		synchronized(mWoT) {
			ObjectSet<Trust> trusts = mWoT.getGivenTrusts(truster);
			int i = 0;
			for(Trust trust : trusts) {
				if(i == XMLTransformer.MAX_IDENTITY_XML_TRUSTEE_AMOUNT)
					break;
				int value = i++ < CHANGES_PER_IMPORT ? random.nextInt(100) : trust.getValue();
				result.trust(trust.getTrustee().getRequestURI().toString(), 0, value, "");
			}
		}
		return result;
	}

	private String measure(String[] request) throws InterruptedException {
		List<Long> nanos = new ArrayList<Long>();
		long end = System.nanoTime() + NANOS_PER_MEASUREMENT;
		while(System.nanoTime() < end) {
			Thread.sleep(MILLIS_BETWEEN_REQUESTS);
			nanos.add(execute(request));
		}
		return format(nanos);
	}

	/** @return The duration in nanoseconds. */
	private long execute(String[] request) {
		SimpleFieldSet params = FcpHarness.sfs(request);
		long start = System.nanoTime();
		FCPPluginMessage reply = mWoT.getFCPInterface().handlePluginFCPMessage(null,
			FCPPluginMessage.construct(params, null));
		long result = System.nanoTime() - start;
		if(!reply.success)
			throw new AssertionError(reply.errorMessage);
		return result;
	}

	private static String format(List<Long> nanos) {
		List<Long> sorted = new ArrayList<Long>(nanos);
		Collections.sort(sorted);
		int size = sorted.size();
		return String.format("%d, median %.2f ms, 95 %% %.2f ms, max. %.2f ms", size,
			sorted.get(size / 2) / 1e6, sorted.get(size * 95 / 100) / 1e6,
			sorted.get(size - 1) / 1e6);
	}

}
