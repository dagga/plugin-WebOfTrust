/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;

import org.junit.Before;
import org.junit.Ignore;

import freenet.node.Node;
import freenet.node.NodeInitException;
import freenet.pluginmanager.PluginInfoWrapper;
import plugins.WebOfTrust.tnr.dbfixture.DatabaseContentDump;

/**
 * Version of {@link AbstractMultiNodeTest} for tests which need to put a given database file in
 * place before WoT is loaded into the node, for example to test the upgrade of the database of a
 * previous release by {@link WebOfTrust#runPlugin(freenet.pluginmanager.PluginRespirator)}.
 *
 * It runs a single node, and does NOT load WoT into it automatically: The child class first
 * calls {@link #installDatabase(File)}, then {@link #loadWoT()} or {@link #tryLoadWoT()}.
 * As {@link #getWoTCount()} is 0 the parent class' {@code @After} function doesn't check the
 * database, use {@link #unloadWoTAndReopenDatabase()} for that. */
@Ignore("Is ignored so it can be abstract.")
public abstract class AbstractDatabaseFileNodeTest extends AbstractMultiNodeTest {

	@Override public final int getNodeCount() {
		return 1;
	}

	/** 0: The child class loads WoT itself by {@link #loadWoT()}. */
	@Override public final int getWoTCount() {
		return 0;
	}

	/**
	 * False: The IdentityDownloaders keep running as in a real node, so their state is real,
	 * which {@link WebOfTrust#verifyAndCorrectStoredScores()} checks: Terminating them would
	 * abort their downloads and make the check fail.
	 * The threads which change the database on their own, the IntroductionClient, the
	 * IntroductionServer and the IdentityInserter, are terminated by {@link #tryLoadWoT()}.
	 * The node has no peers, so nothing is downloaded and the test is deterministic. */
	@Override public final boolean shouldTerminateAllWoTThreads() {
		return false;
	}

	/**
	 * Starts the node, as {@link AbstractMultiNodeTest} only does that for multiple nodes.
	 * Without that, jobs which loading WoT queues at the node's persistence layer never run, and
	 * the node's shutdown hook waits for them for 100 seconds per node when the JVM exits.
	 * The node has no peers, so WoT cannot download or upload anything. */
	@Before public final void startNode() throws NodeInitException {
		getNode().start(true);
	}

	/** The file which {@link WebOfTrust#getDatabaseFile()} will use in the node. */
	protected final File getNodeDatabaseFile() {
		File directory = new File(getNode().getUserDir(), WebOfTrustInterface.WOT_NAME);
		return new File(directory, WebOfTrust.DATABASE_FILENAME);
	}

	/**
	 * Copies the given database file to {@link #getNodeDatabaseFile()}.
	 * Must be called before {@link #loadWoT()}.
	 * @return The copy. */
	protected final File installDatabase(File source) throws IOException {
		File target = getNodeDatabaseFile();
		File directory = target.getParentFile();
		assertTrue(directory.isDirectory() || directory.mkdirs());
		assertFalse(target.exists());
		File copy = DatabaseContentDump.copy(source, directory);
		assertTrue(copy.equals(target) || copy.renameTo(target));
		return target;
	}

	/**
	 * Loads WoT into the node and terminates its threads which change the database on their own,
	 * see {@link #shouldTerminateAllWoTThreads()}: E.g. creating an OwnIdentity triggers the
	 * IntroductionClient, which deletes puzzles.
	 * @return The WoT, or null if loading it failed, i.e. if
	 *     {@link WebOfTrust#runPlugin(freenet.pluginmanager.PluginRespirator)} threw. */
	protected final WebOfTrust tryLoadWoT() {
		Node node = getNode();
		// Does not throw if runPlugin() throws. It then returns null or, as of fred build01507,
		// the wrapper of the plugin which isn't loaded.
		PluginInfoWrapper wrapper = node.getPluginManager().startPluginFile(WOT_JAR_FILE, false);
		if(!node.getPluginManager().isPluginLoaded(WebOfTrust.class.getName()))
			return null;
		assertNotNull(wrapper);
		WebOfTrust wot = (WebOfTrust) wrapper.getPlugin();
		wot.getIntroductionClient().terminate();
		wot.getIntroductionServer().terminate();
		wot.getIdentityInserter().terminate();
		return wot;
	}

	/** Same as {@link #tryLoadWoT()} but fails the test if loading failed. */
	protected final WebOfTrust loadWoT() {
		WebOfTrust wot = tryLoadWoT();
		assertNotNull("Loading WoT failed, see the log", wot);
		return wot;
	}

	/** Unloads WoT from the node, like the node does at shutdown. */
	protected final void unloadWoT() {
		WebOfTrust wot = getWebOfTrust();
		getNode().getPluginManager().killPlugin(wot, Long.MAX_VALUE);
		assertFalse(getNode().getPluginManager().isPluginLoaded(WebOfTrust.class.getName()));
	}

	/** Opens the database without checks of its format version, and without upgrading it. */
	protected static final Db4oDatabase openDb4oDatabase(File file) {
		return new Db4oDatabase(Db4oDatabaseFile.openContainer(file, false));
	}

	/**
	 * Unloads WoT, then opens its database with the unit test constructor and checks its
	 * integrity, like {@link AbstractMultiNodeTest#testDatabaseIntegrityAfterTermination()}.
	 * @return The reopened WoT, the caller must {@link WebOfTrust#terminate()} it. */
	protected final WebOfTrust unloadWoTAndReopenDatabase() {
		File database = getWebOfTrust().getDatabaseFile();
		unloadWoT();
		WebOfTrust reopened = new WebOfTrust(database.toString());
		assertTrue(reopened.verifyDatabaseIntegrity());
		assertTrue(reopened.verifyAndCorrectStoredScores());
		return reopened;
	}

}
