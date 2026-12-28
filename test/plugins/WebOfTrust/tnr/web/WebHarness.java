/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.web;

import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.ui.web.WebInterface;
import plugins.WebOfTrust.ui.web.WebInterfaceToadlet;
import freenet.clients.http.Cookie;
import freenet.clients.http.HTTPRequestImpl;
import freenet.clients.http.ReceivedCookie;
import freenet.clients.http.RedirectException;
import freenet.clients.http.Toadlet;
import freenet.clients.http.ToadletContext;
import freenet.l10n.BaseL10n.LANGUAGE;
import freenet.l10n.NodeL10n;
import freenet.node.Node;
import freenet.support.MultiValueTable;
import freenet.support.SimpleReadOnlyArrayBucket;
import freenet.support.api.Bucket;
import freenet.support.io.BucketTools;

/**
 * Requests pages of the {@link WebInterface} of a WoT which runs in a node, without a web server:
 * The Toadlets are called directly with a {@link ToadletContext} which keeps the cookie of the
 * session, like the browser of a single user.
 *
 * {@link #get(String, String...)} and {@link #post(String, String...)} return a text for golden
 * files: status and target of a redirect, then the content of the page without the menu and
 * status bar of fred, with one HTML element per line. Dates, durations and the form password are
 * masked, and numbers with at least four digits, as those are the editions of the seed identities.
 * Rows of tables, entries of select boxes and properties are sorted, as they are in the order of
 * an unsorted query of the database or of a HashMap. For the order of sorted identities see
 * {@link #getOrder()}. */
public final class WebHarness {

	private static final String UTF8 = "UTF-8";

	private static final Pattern ROWS = Pattern.compile("(?:<tr>(?:(?!<th|</tr>).)*</tr>\\s*)+",
		Pattern.DOTALL);

	private static final Pattern ROW = Pattern.compile("<tr>.*?</tr>", Pattern.DOTALL);

	private static final Pattern OPTIONS = Pattern.compile("(?:<option (?:(?!</option>).)*"
		+ "</option>\\s*)+", Pattern.DOTALL);

	private static final Pattern OPTION = Pattern.compile("<option .*?</option>", Pattern.DOTALL);

	/** The text of the HashMap of an identity. */
	private static final Pattern PROPERTIES = Pattern.compile("(?<=\\{)[^{}]*=[^{}]*(?=\\}</p>)");

	private static final Pattern PROPERTY = Pattern.compile("[^=, ]+=[^=, ]+");

	private static final Pattern NICKNAME = Pattern.compile("ShowIdentity[^>]*>([^<>@]+)@");

	private final Node mNode;

	private final WebInterface mWebInterface;

	/** "name=value" of the cookie of the session, or null. */
	private volatile String mCookie = null;

	private List<String> mOrder = null;

	/** The node of tests has disabled its web interface, so WoT has not created its own one. */
	public WebHarness(WebOfTrust wot) {
		mNode = wot.getPluginRespirator().getNode();
		// By default it is the one of the machine which runs the test.
		NodeL10n.getBase().setLanguage(LANGUAGE.ENGLISH);
		wot.setLanguage(LANGUAGE.ENGLISH);
		// The menu of WoT is the second one, so there must be a first one.
		mNode.clientCore.getToadletContainer().getPageMaker()
			.addNavigationCategory("/", "Test", "Test", null);
		mWebInterface = new WebInterface(wot, WebOfTrust.SELF_URI);
	}

	/** Another browser, thus without session, which uses the same WebInterface. */
	public WebHarness(WebHarness other) {
		mNode = other.mNode;
		mWebInterface = other.mWebInterface;
	}

	/** Call this before the node is terminated. */
	public void close() {
		mWebInterface.unload();
	}

	/** The reply to a single request. */
	private static final class Reply {
		String mStatus = null;
		String mLocation = null;
		final ByteArrayOutputStream mData = new ByteArrayOutputStream();
	}

	/** @param page Name of the page, for example "KnownIdentities".
	 *  @param params Alternating keys and values. */
	public String get(String page, String... params) throws Exception {
		return request("GET", page, params, new String[0]);
	}

	/** Submits a form, including the password which protects against forged requests. */
	public String post(String page, String... parts) throws Exception {
		return request("POST", page, new String[0], parts);
	}

	/** Submits a form to a page which needs parameters in its URI. */
	public String post(String page, String[] params, String... parts) throws Exception {
		return request("POST", page, params, parts);
	}

	/** @return The nicknames of the identities in the tables of the last page, in the order in
	 *      which the page contains them. Without the identities which have none. */
	public List<String> getOrder() {
		return mOrder;
	}

	/** Logs in with the own identity of the given ID. */
	public void logIn(String ownIdentityID) throws Exception {
		String reply = post("LogIn", "OwnIdentityID", ownIdentityID, "redirect-target",
			WebOfTrust.SELF_URI);
		assertTrue(reply, reply.startsWith("302 Found\nLocation: " + WebOfTrust.SELF_URI + "\n"));
	}

	private WebInterfaceToadlet getToadlet(String page) throws Exception {
		for(Class<?> c : WebInterface.class.getDeclaredClasses()) {
			if(!WebInterfaceToadlet.class.isAssignableFrom(c))
				continue;
			WebInterfaceToadlet toadlet
				= mWebInterface.getToadlet(c.asSubclass(WebInterfaceToadlet.class));
			if(toadlet.getURI().getPath().equals(WebOfTrust.SELF_URI + "/" + page))
				return toadlet;
		}
		throw new IllegalArgumentException("Unknown page: " + page);
	}

	private String request(String method, String page, String[] params, String[] parts)
			throws Exception {

		WebInterfaceToadlet toadlet = getToadlet(page);
		String query = encode(params);
		URI uri = new URI(toadlet.getURI() + (query.isEmpty() ? "" : "?" + query));
		Reply reply = new Reply();
		ToadletContext context = newContext(toadlet, uri, reply);
		try {
			if(method.equals("GET")) {
				toadlet.handleMethodGET(uri, new HTTPRequestImpl(uri, null, context, method),
					context);
			} else {
				// The last value counts, so a test can give a wrong password.
				String form = "formPassword=" + mNode.clientCore.formPassword + "&"
					+ encode(parts);
				toadlet.handleMethodPOST(uri, new HTTPRequestImpl(uri,
					new SimpleReadOnlyArrayBucket(form.getBytes(UTF8)), context, method), context);
			}
		} catch(RedirectException e) {
			// fred does this for pages which throw it.
			reply.mStatus = "RedirectException";
			reply.mLocation = e.getTarget().toString();
		}
		return format(reply);
	}

	private static String encode(String[] keysAndValues) throws Exception {
		StringBuilder result = new StringBuilder();
		for(int i = 0; i < keysAndValues.length; i += 2) {
			result.append(i == 0 ? "" : "&").append(URLEncoder.encode(keysAndValues[i], UTF8))
				.append('=').append(URLEncoder.encode(keysAndValues[i + 1], UTF8));
		}
		return result.toString();
	}

	/** Only offers what the pages of WoT and the PageMaker of fred use. */
	private ToadletContext newContext(Toadlet toadlet, URI uri, Reply reply) {
		MultiValueTable<String, String> headers = new MultiValueTable<String, String>();
		headers.put("content-type", "application/x-www-form-urlencoded");

		return (ToadletContext)Proxy.newProxyInstance(ToadletContext.class.getClassLoader(),
			new Class<?>[] { ToadletContext.class }, (proxy, method, arguments) -> {
				switch(method.getName()) {
					case "checkFullAccess":
					case "isAllowedFullAccess":
						return true;
					case "isAdvancedModeEnabled":
						return false;
					case "activeToadlet":
						return toadlet;
					case "getUri":
						return uri;
					case "getHeaders":
						return headers;
					case "getContainer":
						return mNode.clientCore.getToadletContainer();
					case "getPageMaker":
						return mWebInterface.getPageMaker();
					case "getAlertManager":
						return mNode.clientCore.alerts;
					case "getBucketFactory":
						return mNode.clientCore.tempBucketFactory;
					case "getCookie":
						return getCookie();
					case "setCookie":
						Cookie cookie = (Cookie)arguments[0];
						mCookie = cookie.getName() + "=" + cookie.getValue();
						return null;
					case "sendReplyHeaders":
						reply.mStatus = arguments[0] + " " + arguments[1];
						@SuppressWarnings("unchecked")
						MultiValueTable<String, String> replyHeaders
							= (MultiValueTable<String, String>)arguments[2];
						if(replyHeaders != null)
							reply.mLocation = replyHeaders.getFirst("Location");
						return null;
					case "writeData":
						if(arguments[0] instanceof Bucket)
							reply.mData.write(BucketTools.toByteArray((Bucket)arguments[0]));
						else if(arguments.length == 1)
							reply.mData.write((byte[])arguments[0]);
						else {
							reply.mData.write((byte[])arguments[0], (Integer)arguments[1],
								(Integer)arguments[2]);
						}
						return null;
					default:
						throw new UnsupportedOperationException(method.toString());
				}
			});
	}

	private ReceivedCookie getCookie() throws Exception {
		if(mCookie == null)
			return null;
		Method parseHeader = ReceivedCookie.class.getDeclaredMethod("parseHeader", String.class);
		parseHeader.setAccessible(true);
		return (ReceivedCookie)((List<?>)parseHeader.invoke(null, mCookie)).get(0);
	}

	private String format(Reply reply) throws Exception {
		StringBuilder result = new StringBuilder(reply.mStatus).append('\n');
		if(reply.mLocation != null) // The text for browsers which don't redirect is of fred.
			return result.append("Location: ").append(reply.mLocation).append('\n').toString();

		String html = reply.mData.toString(UTF8);
		int content = html.indexOf("<div id=\"content\"");
		html = content < 0 ? html : html.substring(content);
		html = html.replace(mNode.clientCore.formPassword, "<masked>")
			.replaceAll("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}", "(date)")
			.replaceAll("[0-9]+m ago", "(duration) ago")
			.replaceAll(": [0-9]+[.][0-9]+(E-[0-9]+)?<", ": (duration)<")
			// Queued downloads of equal priority are in random order.
			.replaceAll("<tr>\\s*<td>\\s*[0-9]+\\s*</td>", "<tr><td>(index)</td>")
			.replaceAll("(?<=[>/ \n])[0-9]{4,}(?=[\"<\n])", "(edition)");
		mOrder = new ArrayList<String>();
		for(Matcher link = NICKNAME.matcher(html); link.find(); )
			mOrder.add(link.group(1));
		html = sort(html, ROWS, ROW, "");
		html = sort(html, OPTIONS, OPTION, "");
		html = sort(html, PROPERTIES, PROPERTY, ", ");
		for(String line : html.replaceAll("<(?![/m])", "\n<").split("\n")) {
			if(!line.trim().isEmpty())
				result.append(line.trim()).append('\n');
		}
		return result.toString();
	}

	private static String sort(String html, Pattern groupPattern, Pattern entryPattern,
			String separator) {

		StringBuffer result = new StringBuffer();
		Matcher groups = groupPattern.matcher(html);
		while(groups.find()) {
			List<String> entries = new ArrayList<String>();
			Matcher entry = entryPattern.matcher(groups.group());
			while(entry.find())
				entries.add(entry.group());
			Collections.sort(entries);
			groups.appendReplacement(result,
				Matcher.quoteReplacement(String.join(separator, entries)));
		}
		return groups.appendTail(result).toString();
	}

}
