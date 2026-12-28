/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.fcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.tnr.IdentityXml;
import freenet.clients.fcp.FCPPluginMessage;
import freenet.keys.FreenetURI;
import freenet.support.Base64;
import freenet.support.SimpleFieldSet;

/**
 * A {@link WebOfTrust} whose identities have short names, for the non-regression tests (TNR) of
 * the order and the consistency of what FCP clients see.
 *
 * The functions which read send FCP messages and return the entries of the reply in the order of
 * the reply: Identities by their name, a {@link Trust} or {@link Score} as "Truster&gt;Trustee".
 * They can be called by any thread.
 *
 * The keys of non-own identities are derived from the names with which they were created, so their
 * IDs are the same in each run. They are no real keys. */
final class NamedNetwork {

	final WebOfTrust mWoT;

	/** Key = name. */
	private final Map<String, String> mIDs = new HashMap<String, String>();

	/** Key = ID. */
	private final Map<String, String> mNames = new HashMap<String, String>();

	/** Key = ID. */
	private final Map<String, String> mRequestURIs = new HashMap<String, String>();

	NamedNetwork(WebOfTrust wot) {
		mWoT = wot;
	}

	/** For the same database after it was closed and opened again. */
	NamedNetwork(WebOfTrust reopened, NamedNetwork old) {
		this(reopened);
		mIDs.putAll(old.mIDs);
		mNames.putAll(old.mNames);
		mRequestURIs.putAll(old.mRequestURIs);
	}

	// Names

	private void setName(String id, String name) {
		assertNull("Name is used already: " + name, mIDs.put(name, id));
		mNames.put(id, name);
	}

	/** Gives the name to the identity with the given request URI, which the WebOfTrust does not
	 *  need to know yet. */
	void declareKey(String name, String requestURI) throws Exception {
		String id = Base64.encode(new FreenetURI(requestURI).getRoutingKey());
		setName(id, name);
		mRequestURIs.put(id, requestURI);
	}

	/** Gives names to non-own identities which the WebOfTrust does not know yet, for example
	 *  because they will be part of a trust list later. */
	void declare(String... names) throws Exception {
		for(String name : names) {
			declareKey(name, "USK@" + hash("routing key of " + name) + ","
				+ hash("crypto key of " + name) + ",AQACAAE/WebOfTrust/0");
		}
	}

	private static String hash(String text) throws Exception {
		return Base64.encode(MessageDigest.getInstance("SHA-256")
			.digest(text.getBytes(StandardCharsets.UTF_8)));
	}

	/**
	 * Replaces the names of the given identities by prefix + "1", prefix + "2", ...
	 *
	 * The order of a reply whose database query is not sorted is not specified, see
	 * {@link ReplyOrderTest}. By naming identities which are equal otherwise in the order of such a
	 * reply, the expected order of what depends on it can be written down. */
	void rename(List<String> names, String prefix) {
		List<String> ids = new ArrayList<String>();
		for(String name : names) {
			String id = mIDs.remove(name);
			assertNotNull(name, id);
			ids.add(id);
		}
		for(int i = 0; i < ids.size(); ++i)
			setName(ids.get(i), prefix + (i + 1));
	}

	String id(String name) {
		String id = mIDs.get(name);
		assertNotNull(name, id);
		return id;
	}

	String name(String id) {
		String name = mNames.get(id);
		assertNotNull(id, name);
		return name;
	}

	String requestURI(String name) {
		return mRequestURIs.get(id(name));
	}

	/** @return The names of the identities whose name is the given prefix and a number. */
	static List<String> numbered(String prefix, int count) {
		List<String> result = new ArrayList<String>();
		for(int i = 1; i <= count; ++i)
			result.add(prefix + i);
		return result;
	}

	// Changes

	/** Creates an {@link OwnIdentity} which publishes a trust list. */
	void createOwn(String name, String insertURI) throws Exception {
		OwnIdentity own = mWoT.createOwnIdentity(new FreenetURI(insertURI), name, true, null);
		declareKey(name, own.getRequestURI().toString());
	}

	/** Adds non-own identities which nobody trusts yet, in the given order. */
	void add(List<String> names) throws Exception {
		for(String name : names) {
			if(!mIDs.containsKey(name))
				declare(name);
			assertEquals(id(name), mWoT.addIdentity(requestURI(name)).getID());
		}
	}

	/** Sets a trust of an own identity. */
	void setTrust(String truster, String trustee, int value) throws Exception {
		mWoT.setTrust(id(truster), id(trustee), (byte)value, "");
	}

	void removeTrust(String truster, String trustee) throws Exception {
		mWoT.removeTrust(id(truster), id(trustee));
	}

	/** Imports an edition with a trust list as if it had been downloaded.
	 *  @param trusts "Trustee=value" or "Trustee=value:comment", in the order of the list. */
	void publish(String name, long edition, List<String> trusts) {
		publish(name, edition, true, trusts);
	}

	void publish(String name, long edition, String... trusts) {
		publish(name, edition, List.of(trusts));
	}

	/** Imports an edition which says that the identity does not publish its trust list. */
	void publishWithoutTrustList(String name, long edition) {
		publish(name, edition, false, List.of());
	}

	private void publish(String name, long edition, boolean trustList, List<String> trusts) {
		// Not the name: Nicknames cannot be changed, but rename() can be called at any time.
		IdentityXml xml = new IdentityXml("Publisher", trustList);
		for(String trust : trusts) {
			String[] nameAndValue = trust.split("=", 2);
			String[] valueAndComment = nameAndValue[1].split(":", 2);
			xml.trust(requestURI(nameAndValue[0]), 0,
				Integer.parseInt(valueAndComment[0]),
				valueAndComment.length > 1 ? valueAndComment[1] : "");
		}
		xml.importAs(mWoT, requestURI(name), edition);
	}

	/** @return "Trustee=value" for each of the trustees, for {@link #publish}. */
	static List<String> trusts(List<String> trustees, int value) {
		List<String> result = new ArrayList<String>();
		for(String trustee : trustees)
			result.add(trustee + "=" + value);
		return result;
	}

	// Reading via FCP

	/** Sends a FCP message, which must succeed. */
	SimpleFieldSet request(String... keysAndValues) {
		FCPPluginMessage reply = mWoT.getFCPInterface().handlePluginFCPMessage(null,
			FCPPluginMessage.construct(FcpHarness.sfs(keysAndValues), null));
		assertNotEquals(reply.errorMessage, "Error", reply.params.get("Message"));
		return reply.params;
	}

	List<String> getIdentities() {
		return getIdentities("");
	}

	List<String> getIdentities(String context) {
		return identities(request("Message", "GetIdentities", "Context", context),
			"Identities.#.ID", "Identities.Amount");
	}

	List<String> getOwnIdentities() {
		return identities(request("Message", "GetOwnIdentities"));
	}

	List<String> getTrusters(String name) {
		return identities(request("Message", "GetTrusters", "Identity", id(name),
			"Context", ""));
	}

	List<String> getTrustees(String name) {
		return identities(request("Message", "GetTrustees", "Identity", id(name),
			"Context", ""));
	}

	/** @param truster Null for the Scores of all own identities.
	 *  @param selection "+", "-" or "0". */
	List<String> getIdentitiesByScore(String truster, String selection) {
		SimpleFieldSet reply = truster != null
			? request("Message", "GetIdentitiesByScore", "Truster", id(truster),
				"Selection", selection, "Context", "")
			: request("Message", "GetIdentitiesByScore", "Selection", selection, "Context", "");
		// Not "Scores.Amount": It is always 1, see FcpGoldenTest.
		return pairs(reply, "Scores", "Amount");
	}

	List<String> getTrusts() {
		return pairs(request("Message", "GetTrusts"), "Trusts", "Trusts.Amount");
	}

	List<String> getScores() {
		return pairs(request("Message", "GetScores"), "Scores", "Scores.Amount");
	}

	private List<String> identities(SimpleFieldSet reply) {
		return identities(reply, "Identity#", "Amount");
	}

	private List<String> identities(SimpleFieldSet reply, String idKey, String amountKey) {
		List<String> result = new ArrayList<String>();
		for(String id; (id = reply.get(idKey.replace("#", "" + result.size()))) != null; )
			result.add(name(id));
		assertEquals(reply.get(amountKey), "" + result.size());
		return result;
	}

	private List<String> pairs(SimpleFieldSet reply, String type, String amountKey) {
		List<String> result = new ArrayList<String>();
		int amount = Integer.parseInt(reply.get(amountKey));
		for(int i = 0; i < amount; ++i) {
			result.add(name(reply.get(type + "." + i + ".Truster")) + ">"
				+ name(reply.get(type + "." + i + ".Trustee")));
		}
		return result;
	}

	/** @return The value of the trust, null if there is none. */
	Integer getTrust(String truster, String trustee) {
		return value(request("Message", "GetTrust", "Truster", id(truster),
			"Trustee", id(trustee)).get("Trusts.0.Value"));
	}

	/** @return The value of the {@link Score}, null if there is none. */
	Integer getScore(String truster, String trustee) {
		return value(request("Message", "GetScore", "Truster", id(truster),
			"Trustee", id(trustee)).get("Scores.0.Value"));
	}

	static Integer value(String value) {
		assertNotNull(value);
		return value.equals("Nonexistent") ? null : Integer.valueOf(value);
	}

	/** @return The non-own identity or {@link OwnIdentity} as stored in the database. */
	Identity get(String name) throws Exception {
		return mWoT.getIdentityByID(id(name));
	}

}
