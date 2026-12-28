/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.fcp;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import plugins.WebOfTrust.SubscriptionManager;
import freenet.clients.fcp.FCPPluginMessage;
import freenet.support.SimpleFieldSet;

/**
 * An FCP client which is subscribed to Identities, Trusts and Scores and formats each event
 * notification as a line, in the order in which it receives them. For example:
 *
 *     Trust H>A: 100 "comment" of edition 1 -> none
 *     Score O>A: value 40, rank 2, capacity 16 -> none
 *     Identity H: Identity "Publisher" edition 1 Fetched, trust list -> ...
 *
 * The complete format of the notifications is tested by {@link SubscriptionWireFormatTest}. */
final class EventRecorder {

	private static final String[] TYPES = { "Identities", "Trusts", "Scores" };

	private final NamedNetwork mNetwork;

	private final CapturingFcpClient mClient = new CapturingFcpClient(FcpHarness.CONNECTION_ID);

	/** Subscribes, and discards the synchronization. */
	EventRecorder(NamedNetwork network) throws Exception {
		mNetwork = network;
		mClient.install(network.mWoT);
		for(String type : TYPES) {
			assertEquals("Subscribed", network.mWoT.getFCPInterface().handlePluginFCPMessage(
				mClient.getConnection(), FCPPluginMessage.construct(
					FcpHarness.sfs("Message", "Subscribe", "To", type), null))
				.params.get("Message"));
		}
		deploy();
	}

	UUID getClientID() {
		return mClient.getID();
	}

	/** Makes WoT send all stored notifications.
	 *  @return The messages in the order in which the client received them. */
	List<FCPPluginMessage> deploy() {
		SubscriptionManager manager = mNetwork.mWoT.getSubscriptionManager();
		int stored = manager.getPendingNotificationAmount();
		manager.run();
		assertEquals(0, manager.getPendingNotificationAmount());
		List<FCPPluginMessage> result = takeReceived();
		assertEquals(stored, result.size());
		return result;
	}

	/** @return The messages which were received since the last call, without causing WoT to send
	 *      more. */
	List<FCPPluginMessage> takeReceived() {
		return mClient.takeReceived();
	}

	/** @return A line for each event since the last call. */
	List<String> takeEvents() {
		List<String> result = new ArrayList<String>();
		for(FCPPluginMessage message : deploy())
			result.add(format(message));
		return result;
	}

	private String format(FCPPluginMessage message) {
		SimpleFieldSet params = message.params;
		assertEquals("ObjectChangedEvent", params.get("Message"));
		SimpleFieldSet before = params.subset("Before");
		SimpleFieldSet after = params.subset("After");
		String type = params.get("SubscriptionType");
		if(type.equals("Identities")) {
			String id = before.get("Identities.0.ID");
			return "Identity " + mNetwork.name(id != null ? id : after.get("Identities.0.ID"))
				+ ": " + formatIdentity(before) + " -> " + formatIdentity(after);
		}
		String object = type + ".0.";
		SimpleFieldSet existing = before.get(object + "Truster") != null ? before : after;
		return type.substring(0, type.length() - 1) + " "
			+ mNetwork.name(existing.get(object + "Truster")) + ">"
			+ mNetwork.name(existing.get(object + "Trustee")) + ": "
			+ (type.equals("Trusts") ? formatTrust(before) + " -> " + formatTrust(after)
				: formatScore(before) + " -> " + formatScore(after));
	}

	private static String formatIdentity(SimpleFieldSet sfs) {
		if(sfs == null || sfs.get("Identities.0.ID") == null)
			return "none";
		String uri = sfs.get("Identities.0.RequestURI");
		String nickname = sfs.get("Identities.0.Nickname");
		return sfs.get("Identities.0.Type") + (nickname != null ? " \"" + nickname + '"' : "")
			+ " edition " + uri.substring(uri.lastIndexOf('/') + 1)
			+ " " + sfs.get("Identities.0.CurrentEditionFetchState")
			+ (Boolean.parseBoolean(sfs.get("Identities.0.PublishesTrustList"))
				? ", trust list" : ", no trust list");
	}

	private static String formatTrust(SimpleFieldSet sfs) {
		String value = sfs.get("Trusts.0.Value");
		return value.equals("Nonexistent") ? "none"
			: value + " \"" + sfs.get("Trusts.0.Comment") + "\" of edition "
				+ sfs.get("Trusts.0.TrusterEdition");
	}

	private static String formatScore(SimpleFieldSet sfs) {
		String value = sfs.get("Scores.0.Value");
		return value.equals("Nonexistent") ? "none" : "value " + value
			+ ", rank " + sfs.get("Scores.0.Rank")
			+ ", capacity " + sfs.get("Scores.0.Capacity");
	}

}
