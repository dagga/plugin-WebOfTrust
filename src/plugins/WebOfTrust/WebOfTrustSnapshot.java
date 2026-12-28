/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.DatabaseSnapshot;
import plugins.WebOfTrust.introduction.IntroductionPuzzleStore;
import plugins.WebOfTrust.ui.fcp.FCPInterface;
import freenet.pluginmanager.PluginRespirator;

/**
 * What a {@link WebOfTrust} contained after its last commit. See {@link DatabaseSnapshot} for what
 * must be considered, especially that the objects of the {@link WebOfTrust} must not be passed to
 * this and vice versa.
 *
 * Use {@link WebOfTrust#read(Reader)} to get one, it ensures that it is closed. */
final class WebOfTrustSnapshot extends WebOfTrustQueries implements AutoCloseable {

	private final DatabaseSnapshot mSnapshot;

	private final IntroductionPuzzleStore mPuzzleStore;

	/** @param snapshot Is closed by {@link #close()}. */
	WebOfTrustSnapshot(DatabaseSnapshot snapshot) {
		mSnapshot = snapshot;
		mPuzzleStore = new IntroductionPuzzleStore(this);
	}

	@Override public void close() {
		mSnapshot.close();
	}

	/** The objects which are queried from this get it as their database, so their getters work. */
	@Override public Database getDatabase() {
		return mSnapshot;
	}

	@Override public IntroductionPuzzleStore getIntroductionPuzzleStore() {
		return mPuzzleStore;
	}

	// The rest of WoT is not part of a commit.

	@Override protected PluginRespirator getPluginRespirator() {
		throw new UnsupportedOperationException();
	}

	@Override protected SubscriptionManager getSubscriptionManager() {
		throw new UnsupportedOperationException();
	}

	@Override protected FCPInterface getFCPInterface() {
		throw new UnsupportedOperationException();
	}

}
