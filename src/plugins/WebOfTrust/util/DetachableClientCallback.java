/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.util;

import java.util.Objects;

import freenet.client.FetchException;
import freenet.client.FetchResult;
import freenet.client.InsertException;
import freenet.client.async.BaseClientPutter;
import freenet.client.async.ClientBaseCallback;
import freenet.client.async.ClientContext;
import freenet.client.async.ClientGetCallback;
import freenet.client.async.ClientGetter;
import freenet.client.async.ClientPutCallback;
import freenet.client.async.ClientPutter;
import freenet.client.async.USKRetrieverCallback;
import freenet.keys.FreenetURI;
import freenet.keys.USK;
import freenet.node.RequestClient;
import freenet.support.api.Bucket;
import freenet.support.io.Closer;
import freenet.support.io.ResumeFailedException;

/**
 * Give this to the node instead of the object which shall get the callbacks, and call
 * {@link #detach()} when WoT is unloaded.
 *
 * The node keeps the callback of a request for up to 10 minutes after it has finished or was
 * cancelled, for example in the timeout job of freenet.node.RequestSender. If that referred to WoT,
 * the unloaded WoT could not be garbage collected for so long. But its clients only notice then
 * that they must connect to the new one, see UnloadTest.
 *
 * All callbacks are passed on until {@link #detach()}. Afterwards this only frees the data. */
public final class DetachableClientCallback
		implements ClientGetCallback, ClientPutCallback, USKRetrieverCallback {

	/** Null after {@link #detach()}. */
	private volatile Targets mTargets;

	/** Never null after {@link #detach()} if the node has asked for it before. */
	private volatile RequestClient mRequestClient;

	private volatile short mPollingPriorityNormal;

	private volatile short mPollingPriorityProgress;

	/** The target as each of the interfaces, null if it does not implement that. */
	private static final class Targets {
		final ClientBaseCallback mBase;
		final ClientGetCallback mGet;
		final ClientPutCallback mPut;
		final USKRetrieverCallback mUSK;

		Targets(Object target) {
			mBase = target instanceof ClientBaseCallback ? (ClientBaseCallback)target : null;
			mGet = target instanceof ClientGetCallback ? (ClientGetCallback)target : null;
			mPut = target instanceof ClientPutCallback ? (ClientPutCallback)target : null;
			mUSK = target instanceof USKRetrieverCallback ? (USKRetrieverCallback)target : null;
		}
	}

	/** @param target Must implement the interfaces for whose requests this is used. */
	public DetachableClientCallback(Object target) {
		mTargets = new Targets(Objects.requireNonNull(target));
	}

	/** Must be called after the requests were cancelled. */
	public void detach() {
		mTargets = null;
	}

	/* ClientBaseCallback */

	@Override public void onResume(ClientContext context) throws ResumeFailedException {
		final Targets targets = mTargets;
		if(targets != null)
			targets.mBase.onResume(context);
	}

	@Override public RequestClient getRequestClient() {
		final Targets targets = mTargets;
		if(targets != null)
			mRequestClient = targets.mBase.getRequestClient();
		return mRequestClient;
	}

	/* ClientGetCallback */

	@Override public void onSuccess(FetchResult result, ClientGetter state) {
		final Targets targets = mTargets;
		if(targets != null)
			targets.mGet.onSuccess(result, state);
		else
			Closer.close(result.asBucket());
	}

	@Override public void onFailure(FetchException e, ClientGetter state) {
		final Targets targets = mTargets;
		if(targets != null)
			targets.mGet.onFailure(e, state);
	}

	/* ClientPutCallback */

	@Override public void onGeneratedURI(FreenetURI uri, BaseClientPutter state) {
		final Targets targets = mTargets;
		if(targets != null)
			targets.mPut.onGeneratedURI(uri, state);
	}

	@Override public void onGeneratedMetadata(Bucket metadata, BaseClientPutter state) {
		final Targets targets = mTargets;
		if(targets != null)
			targets.mPut.onGeneratedMetadata(metadata, state);
		else
			Closer.close(metadata);
	}

	@Override public void onFetchable(BaseClientPutter state) {
		final Targets targets = mTargets;
		if(targets != null)
			targets.mPut.onFetchable(state);
	}

	@Override public void onSuccess(BaseClientPutter state) {
		final Targets targets = mTargets;
		if(targets != null)
			targets.mPut.onSuccess(state);
		else
			free(state);
	}

	@Override public void onFailure(InsertException e, BaseClientPutter state) {
		final Targets targets = mTargets;
		if(targets != null)
			targets.mPut.onFailure(e, state);
		else
			free(state);
	}

	/** The callback has to free what was inserted. */
	private static void free(BaseClientPutter state) {
		if(state instanceof ClientPutter)
			Closer.close(((ClientPutter)state).getData());
	}

	/* USKRetrieverCallback */

	@Override public void onFound(USK usk, long edition, FetchResult data) {
		final Targets targets = mTargets;
		if(targets != null)
			targets.mUSK.onFound(usk, edition, data);
		else
			Closer.close(data.asBucket());
	}

	@Override public short getPollingPriorityNormal() {
		final Targets targets = mTargets;
		if(targets != null)
			mPollingPriorityNormal = targets.mUSK.getPollingPriorityNormal();
		return mPollingPriorityNormal;
	}

	@Override public short getPollingPriorityProgress() {
		final Targets targets = mTargets;
		if(targets != null)
			mPollingPriorityProgress = targets.mUSK.getPollingPriorityProgress();
		return mPollingPriorityProgress;
	}

}
