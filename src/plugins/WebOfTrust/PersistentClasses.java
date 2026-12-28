/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import plugins.WebOfTrust.introduction.IntroductionPuzzle;
import plugins.WebOfTrust.introduction.OwnIntroductionPuzzle;
import plugins.WebOfTrust.network.input.EditionHint;
import plugins.WebOfTrust.network.input.IdentityDownloaderFast;

/** The classes of the objects which WebOfTrust stores in the database. */
final class PersistentClasses {

	/** All subclasses of {@link Persistent}, and Persistent itself. */
	static final List<Class<? extends Persistent>> CLASSES = Collections.unmodifiableList(
		Arrays.<Class<? extends Persistent>>asList(
		Persistent.class,
		Configuration.class,
		Identity.class,
		OwnIdentity.class,
		Trust.class,
		Score.class,
		IdentityDownloaderFast.DownloadSchedulerCommand.class,
		IdentityDownloaderFast.StartDownloadCommand.class,
		IdentityDownloaderFast.StopDownloadCommand.class,
		IdentityFetcher.IdentityFetcherCommand.class,
		IdentityFetcher.AbortFetchCommand.class,
		IdentityFetcher.StartFetchCommand.class,
		IdentityFetcher.UpdateEditionHintCommand.class,
		SubscriptionManager.Client.class,
		SubscriptionManager.Subscription.class,
		SubscriptionManager.IdentitiesSubscription.class,
		SubscriptionManager.ScoresSubscription.class,
		SubscriptionManager.TrustsSubscription.class,
		SubscriptionManager.Notification.class,
		SubscriptionManager.ObjectChangedNotification.class,
		SubscriptionManager.BeginSynchronizationNotification.class,
		SubscriptionManager.EndSynchronizationNotification.class,
		SubscriptionManager.IdentityChangedNotification.class,
		SubscriptionManager.ScoreChangedNotification.class,
		SubscriptionManager.TrustChangedNotification.class,
		EditionHint.class,
		IntroductionPuzzle.class,
		OwnIntroductionPuzzle.class));

	private PersistentClasses() { }

}
