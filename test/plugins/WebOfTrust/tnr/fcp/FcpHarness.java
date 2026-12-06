/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.fcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.ui.fcp.FCPInterface;
import freenet.clients.fcp.FCPPluginConnection;
import freenet.clients.fcp.FCPPluginMessage;
import freenet.pluginmanager.PluginNotFoundException;
import freenet.pluginmanager.PluginReplySender;
import freenet.support.SimpleFieldSet;
import freenet.support.api.Bucket;

/**
 * Sends FCP messages to the {@link FCPInterface} of a {@link WebOfTrust} which runs without a
 * node (see {@link WebOfTrust#WebOfTrust(String)}) and formats the request and reply as a
 * deterministic text for golden files of the non-regression tests (TNR).
 *
 * The format of a single exchange is:
 *
 *     ## Title
 *     > Key=Value               (the request params, sorted)
 *     < success=true            (the FCPPluginMessage fields of the reply)
 *     < errorCode=null
 *     < errorMessage=null
 *     < data=null
 *     Key=Value                 (the reply params, sorted)
 *
 * Values which are random are replaced by {@link #MASK} after checking their syntax:
 * VersionIDs and SubscriptionIDs (random UUIDs), and the values of the keys passed to
 * {@link #setExtraMaskedKeys(String...)}. Random values which are known to the test can instead
 * be replaced by a placeholder with {@link #addReplacement(String, String)}.
 * The detail message of a {@link NullPointerException} differs between JDK versions ("helpful
 * NullPointerExceptions" since Java 14) and is therefore masked as well.
 *
 * The entries of list replies (e.g. "Identities.3.*", or "Nickname3", "Contexts3.Context0" in the
 * older layout) are in the order of an unsorted database query, which differs between JVM
 * versions and is not part of the API. Therefore the entries are renumbered in the order of their
 * IDs, see {@link #renumberEntries(Map)}. All fields of an entry keep a common index, so the
 * correlation of the fields of an entry is still checked. */
public final class FcpHarness {

	public static final String MASK = "<masked>";

	public static final String NPE = NullPointerException.class.getName();

	/** The fixed ID of the FCP client connection, see {@link #newConnection(UUID)}. */
	public static final UUID CONNECTION_ID = UUID.fromString("00000000-0000-0000-0000-0000000000c1");

	private final WebOfTrust mWoT;

	private final StringBuilder mTranscript = new StringBuilder();

	private Set<String> mExtraMaskedKeys = Collections.emptySet();

	private final Map<String, String> mReplacements = new LinkedHashMap<String, String>();

	private Pattern mMaskedKeyPattern = null;

	/** Keys of the entries of list replies in the layout "Identities.3.Nickname". */
	private static final Pattern ENTRY_KEY_NEW
		= Pattern.compile("^(Identities|Trusts|Scores)\\.([0-9]+)(\\..*)$");

	/** Keys of the entries of list replies in the older layout "Nickname3" / "Contexts3.Context0".
	 *  The prefix must be one of these names exactly, so "Context0" (the deprecated contexts of
	 *  a single identity) is not matched. */
	private static final Pattern ENTRY_KEY_OLD = Pattern.compile("^(Identity|ID|Type|Nickname|"
		+ "RequestURI|InsertURI|VersionID|PublishesTrustList|CurrentEditionFetchState|Contexts|"
		+ "Properties|Value|Comment|Score|Rank|Trust|ScoreOwner)([0-9]+)(\\..*)?$");

	/** The fields which identify an entry, in the order in which they are used for sorting.
	 *  "#" is replaced by the index of the entry. */
	private static final String[] ENTRY_ID_FIELDS = { "Identities.#.ID", "Identity#",
		"Scores.#.Truster", "Scores.#.Trustee", "Trusts.#.Truster", "Trusts.#.Trustee" };

	public FcpHarness(WebOfTrust wot) {
		mWoT = wot;
	}

	public FCPInterface getFCPInterface() {
		return mWoT.getFCPInterface();
	}

	/** @return The text which was produced by all exchanges so far. */
	public String getTranscript() {
		return mTranscript.toString();
	}

	/** Appends a line to the transcript, for example a comment or a {@link CanonicalDump}. */
	public void append(String text) {
		mTranscript.append(text);
		if(!text.endsWith("\n"))
			mTranscript.append('\n');
	}

	/** Mask the values of the given keys in the replies of the following exchanges.
	 *  A key matches if it equals the given key after removing a trailing number. */
	public void setExtraMaskedKeys(String... keys) {
		mExtraMaskedKeys = new HashSet<String>();
		Collections.addAll(mExtraMaskedKeys, keys);
	}

	/** Mask the values of all keys which match the given regular expression in the replies of
	 *  the following exchanges. Null to disable. */
	public void setMaskedKeyPattern(String regex) {
		mMaskedKeyPattern = regex != null ? Pattern.compile(regex) : null;
	}

	/** Replace the given random value by the given placeholder wherever it occurs in the
	 *  following exchanges, so the golden file shows which values are equal. */
	public void addReplacement(String randomValue, String placeholder) {
		mReplacements.put(randomValue, placeholder);
	}

	private String replace(String text) {
		if(text == null)
			return null;
		for(Map.Entry<String, String> e : mReplacements.entrySet())
			text = text.replace(e.getKey(), e.getValue());
		return text;
	}

	/** @param keyValuePairs Alternating keys and values. */
	public static SimpleFieldSet sfs(String... keyValuePairs) {
		assertEquals(0, keyValuePairs.length % 2);
		SimpleFieldSet result = new SimpleFieldSet(true);
		for(int i = 0; i < keyValuePairs.length; i += 2)
			result.putOverwrite(keyValuePairs[i], keyValuePairs[i+1]);
		return result;
	}

	/** Sends the message via the new plugin FCP API without a connection, which is how all
	 *  messages except "Subscribe" can be sent. */
	public FCPPluginMessage exchange(String title, String... keyValuePairs) {
		return exchange(title, null, sfs(keyValuePairs));
	}

	/** Sends the message via the new plugin FCP API, i.e.
	 *  {@link FCPInterface#handlePluginFCPMessage(FCPPluginConnection, FCPPluginMessage)}, and
	 *  appends the request and the reply to the transcript. */
	public FCPPluginMessage exchange(String title, FCPPluginConnection connection,
			SimpleFieldSet params) {

		FCPPluginMessage request = FCPPluginMessage.construct(params, null);
		FCPPluginMessage reply = getFCPInterface().handlePluginFCPMessage(connection, request);
		appendExchange(title, request, reply);
		if(reply != null)
			assertEquals(request.identifier, reply.identifier);
		return reply;
	}

	/** Appends an exchange whose request was constructed by the caller. */
	public void appendExchange(String title, FCPPluginMessage request, FCPPluginMessage reply) {
		mTranscript.append("## ").append(title).append('\n');
		for(String line : sortedLines(request.params, true))
			mTranscript.append("> ").append(line).append('\n');
		if(reply == null) {
			mTranscript.append("< (no reply)\n\n");
			return;
		}
		mTranscript.append("< success=").append(reply.success).append('\n');
		mTranscript.append("< errorCode=").append(reply.errorCode).append('\n');
		mTranscript.append("< errorMessage=").append(replace(maskNPE(reply.errorMessage))).append('\n');
		mTranscript.append("< data=").append(reply.data == null ? "null" : "present").append('\n');
		appendParams(reply.params);
		mTranscript.append('\n');
	}

	/** Sends the message via the legacy plugin FCP API {@link FCPInterface#handle(
	 *  PluginReplySender, SimpleFieldSet, Bucket, int)} and appends the request and the reply.
	 *  The legacy API only transports the params of the reply, not its success / errorCode. */
	@SuppressWarnings("deprecation")
	public SimpleFieldSet exchangeLegacy(String title, String... keyValuePairs) {
		SimpleFieldSet params = sfs(keyValuePairs);
		CapturingReplySender sender = new CapturingReplySender();
		getFCPInterface().handle(sender, params, null, 0 /* accesstype is unused */);

		mTranscript.append("## ").append(title).append(" (legacy API)\n");
		for(String line : sortedLines(params, true))
			mTranscript.append("> ").append(line).append('\n');
		mTranscript.append("< replies=").append(sender.mReplies.size()).append('\n');
		for(SimpleFieldSet reply : sender.mReplies)
			appendParams(reply);
		mTranscript.append('\n');
		return sender.mReplies.isEmpty() ? null : sender.mReplies.get(0);
	}

	/** @return The FCPPluginMessage fields and the masked, sorted params of a message which WoT
	 *      sent on its own, e.g. an event notification. */
	public String formatMessage(FCPPluginMessage message) {
		StringBuilder s = new StringBuilder();
		s.append("< reply=").append(message.isReplyMessage()).append('\n');
		if(message.isReplyMessage()) {
			s.append("< success=").append(message.success).append('\n');
			s.append("< errorCode=").append(message.errorCode).append('\n');
			s.append("< errorMessage=").append(replace(maskNPE(message.errorMessage)))
				.append('\n');
		}
		s.append("< data=").append(message.data == null ? "null" : "present").append('\n');
		for(String line : sortedLines(message.params, true))
			s.append(line).append('\n');
		return s.toString();
	}

	private void appendParams(SimpleFieldSet params) {
		if(params == null) {
			mTranscript.append("(params=null)\n");
			return;
		}
		for(String line : sortedLines(params, true))
			mTranscript.append(line).append('\n');
	}

	/** @return The "key=value" lines of the given SimpleFieldSet, sorted by key. If mask is
	 *      true, random values are masked and list entries are renumbered, see the class
	 *      JavaDoc. */
	public List<String> sortedLines(SimpleFieldSet sfs, boolean mask) {
		Map<String, String> map = new TreeMap<String, String>();
		Iterator<String> i = sfs.keyIterator();
		while(i.hasNext()) {
			String key = i.next();
			map.put(key, sfs.get(key));
		}
		if(mask)
			map = renumberEntries(map);

		List<String> lines = new ArrayList<String>(map.size());
		for(Map.Entry<String, String> e : map.entrySet()) {
			String key = e.getKey();
			String value = e.getValue();
			lines.add(key + "=" + (mask ? mask(key, value) : value));
		}
		return lines;
	}

	/** Renumbers the entries of a list reply in the order of their IDs, see class JavaDoc.
	 *  @return A new sorted map. */
	static Map<String, String> renumberEntries(Map<String, String> fields) {
		SortedSet<Integer> indices = new TreeSet<Integer>();
		for(String key : fields.keySet()) {
			Matcher m = matchEntryKey(key);
			if(m != null)
				indices.add(Integer.valueOf(m.group(2)));
		}
		if(indices.size() < 2)
			return new TreeMap<String, String>(fields);

		// Sort the indices by the IDs of their entries
		Map<String, Integer> indexBySortKey = new TreeMap<String, Integer>();
		for(Integer index : indices) {
			StringBuilder sortKey = new StringBuilder();
			for(String idField : ENTRY_ID_FIELDS) {
				String value = fields.get(idField.replace("#", index.toString()));
				sortKey.append(value != null ? value : "").append('|');
			}
			Integer existing = indexBySortKey.put(sortKey.toString(), index);
			if(existing != null) {
				throw new IllegalStateException("Entries " + existing + " and " + index
					+ " have the same IDs, cannot sort them: " + sortKey);
			}
		}

		Map<Integer, Integer> newIndex = new HashMap<Integer, Integer>();
		int next = 0;
		for(Integer oldIndex : indexBySortKey.values())
			newIndex.put(oldIndex, next++);

		Map<String, String> result = new TreeMap<String, String>();
		for(Map.Entry<String, String> e : fields.entrySet()) {
			String key = e.getKey();
			Matcher m = matchEntryKey(key);
			if(m != null) {
				int index = Integer.parseInt(m.group(2));
				String rest = m.group(3) != null ? m.group(3) : "";
				key = m.group(1) + (m.pattern() == ENTRY_KEY_NEW ? "." : "")
					+ newIndex.get(index) + rest;
			}
			if(result.put(key, e.getValue()) != null)
				throw new IllegalStateException("Duplicate key after renumbering: " + key);
		}
		return result;
	}

	private static Matcher matchEntryKey(String key) {
		Matcher m = ENTRY_KEY_NEW.matcher(key);
		if(m.matches())
			return m;
		m = ENTRY_KEY_OLD.matcher(key);
		if(m.matches())
			return m;
		return null;
	}

	private String mask(String key, String value) {
		String lastComponent = key.substring(key.lastIndexOf('.') + 1);
		String name = lastComponent.replaceAll("[0-9]+$", "");
		if(name.equals("VersionID") || name.equals("SubscriptionID")) {
			// Throws if the value is not an UUID
			assertNotNull(UUID.fromString(value));
			String placeholder = mReplacements.get(value);
			return placeholder != null ? placeholder : MASK;
		}
		if(mExtraMaskedKeys.contains(name))
			return MASK;
		if(mMaskedKeyPattern != null && mMaskedKeyPattern.matcher(key).matches())
			return MASK;
		if(name.equals("Description"))
			return replace(maskNPE(value));
		return value;
	}

	private static String maskNPE(String message) {
		if(message != null && message.startsWith(NPE))
			return NPE + " " + MASK;
		return message;
	}

	/** @return A {@link FCPPluginConnection} with the given ID. Only {@link
	 *      FCPPluginConnection#getID()} and {@link Object#toString()} are implemented, which is
	 *      sufficient for the "Subscribe" message as long as the SubscriptionManager does not
	 *      deploy notifications (it never does in unit tests). */
	public static FCPPluginConnection newConnection(final UUID id) {
		return (FCPPluginConnection)Proxy.newProxyInstance(
			FCPPluginConnection.class.getClassLoader(),
			new Class<?>[] { FCPPluginConnection.class },
			new InvocationHandler() {
				@Override public Object invoke(Object proxy, Method method, Object[] args) {
					if(method.getName().equals("getID"))
						return id;
					if(method.getName().equals("toString"))
						return "FcpHarness connection " + id;
					if(method.getName().equals("hashCode"))
						return id.hashCode();
					if(method.getName().equals("equals"))
						return proxy == args[0];
					throw new UnsupportedOperationException(method.toString());
				}
			});
	}

	/** Captures the replies of the legacy plugin FCP API. */
	@SuppressWarnings("deprecation")
	private static final class CapturingReplySender extends PluginReplySender {
		final List<SimpleFieldSet> mReplies = new ArrayList<SimpleFieldSet>();

		CapturingReplySender() {
			super("WebOfTrust", "FcpHarness-connection", "FcpHarness-identifier");
		}

		@Override public void send(SimpleFieldSet params, Bucket bucket)
				throws PluginNotFoundException {
			mReplies.add(params);
		}
	}

	/** Sets the static field FCPInterface.logMINOR, which enables the "*.DeprecatedField" markers
	 *  in the replies. It is normally set by the Logger depending on the log level.
	 *  @return The previous value. */
	public static boolean setLogMINOR(boolean value) {
		try {
			Field f = FCPInterface.class.getDeclaredField("logMINOR");
			f.setAccessible(true);
			boolean old = f.getBoolean(null);
			f.setBoolean(null, value);
			return old;
		} catch(Exception e) {
			throw new RuntimeException(e);
		}
	}

}
