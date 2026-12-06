/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.MalformedURLException;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import freenet.keys.FreenetURI;
import freenet.support.Base64;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Persistent;
import plugins.WebOfTrust.WebOfTrust;

/**
 * Helpers for the XML non-regression tests (TNR) of {@link plugins.WebOfTrust.XMLTransformer}:
 * canonicalisation of exported XML, importing XML from Strings / fixture files, setting up
 * {@link Identity} edition states through APIs which exist on both branch "next" and the
 * IdentityFetcher rewrite branch.
 *
 * Not named "...Test..." because the build runs every class matching that pattern. */
public final class XmlSupport {

	public static final Charset UTF8 = Charset.forName("UTF-8");

	/** Replaces the value of the Version attribute of the root element, which is the build number
	 *  of WoT ({@code Version.getRealVersion()}) and thus changes with every release. */
	public static final String WOT_VERSION_PLACEHOLDER = "@WOT_VERSION@";

	/** Matches the Version attribute of the root element "WebOfTrust". */
	private static final Pattern ROOT_VERSION
		= Pattern.compile("^(<WebOfTrust Version=\")[0-9]+(\")", Pattern.MULTILINE);

	private XmlSupport() {}

	/**
	 * Canonicalises XML produced by XMLTransformer so it can be compared with a golden file
	 * independently of the JDK, the WoT build number and the random order of the trust list:
	 * - Whitespace between tags is removed (the JDKs differ in how they indent), then each tag is
	 *   put on a line of its own without indentation. Attribute values and their escaping are
	 *   kept as the JDK's serializer produced them.
	 * - The value of the Version attribute of the root element is replaced by
	 *   {@link #WOT_VERSION_PLACEHOLDER}. The Version attribute of the inner elements is the
	 *   XML format version and is kept.
	 * - Consecutive &lt;Trust .../&gt; lines are sorted: exportOwnIdentity() shuffles them.
	 * - Consecutive &lt;Property .../&gt; lines are sorted: they come from a HashMap, whose
	 *   iteration order differs between JDK versions (e.g. 11 and 21).
	 * The order of the &lt;Context .../&gt; lines is kept, it is the order of an ArrayList. */
	public static String canonicalize(String xml) {
		String compact = xml.trim().replaceAll(">\\s+<", "><");
		List<String> lines = new ArrayList<String>();
		int start = 0;
		while(start < compact.length()) {
			int end = compact.indexOf("><", start);
			if(end < 0) {
				lines.add(compact.substring(start));
				break;
			}
			lines.add(compact.substring(start, end + 1));
			start = end + 1;
		}

		StringBuilder out = new StringBuilder();
		List<String> run = new ArrayList<String>();
		String runPrefix = null;
		for(String line : lines) {
			String prefix = line.startsWith("<Trust ") ? "<Trust "
			              : line.startsWith("<Property ") ? "<Property " : null;
			if(prefix == null || !prefix.equals(runPrefix))
				flushSorted(run, out);
			runPrefix = prefix;
			if(prefix != null)
				run.add(line);
			else
				out.append(line).append('\n');
		}
		flushSorted(run, out);

		Matcher m = ROOT_VERSION.matcher(out.toString());
		return m.replaceFirst("$1" + WOT_VERSION_PLACEHOLDER + "$2");
	}

	private static void flushSorted(List<String> run, StringBuilder out) {
		Collections.sort(run);
		for(String line : run)
			out.append(line).append('\n');
		run.clear();
	}

	/** Inverse of the placeholder replacement of {@link #canonicalize(String)}, for using golden
	 *  input files: Puts the given WoT build number into the root element. */
	public static String withWotVersion(String xml, long version) {
		return xml.replace(WOT_VERSION_PLACEHOLDER, Long.toString(version));
	}

	public static String exportOwnIdentity(WebOfTrust wot, OwnIdentity identity) throws Exception {
		ByteArrayOutputStream os = new ByteArrayOutputStream();
		wot.getXMLTransformer().exportOwnIdentity(identity, os);
		return new String(os.toByteArray(), UTF8);
	}

	/** Calls {@link plugins.WebOfTrust.XMLTransformer#importIdentity(FreenetURI,
	 *  java.io.InputStream)}. Its return type differs between the branches, it is ignored. */
	public static void importIdentity(WebOfTrust wot, FreenetURI uri, String xml) {
		importIdentity(wot, uri, xml.getBytes(UTF8));
	}

	public static void importIdentity(WebOfTrust wot, FreenetURI uri, byte[] xml) {
		wot.getXMLTransformer().importIdentity(uri, new ByteArrayInputStream(xml));
	}

	/** @return The fixture file test/fixtures/xml/&lt;name&gt; as String. */
	public static String readFixture(String name) {
		return GoldenFiles.read(GoldenFiles.getFile("xml/" + name));
	}

	public static FreenetURI uri(String requestURI, long edition) {
		try {
			return new FreenetURI(requestURI).setSuggestedEdition(edition);
		} catch(MalformedURLException e) {
			throw new RuntimeException(e);
		}
	}

	/** Sets the raw edition and FetchState of an Identity using the public "force" setters which
	 *  exist on both branches, and stores it. Does not touch the last-fetched date.
	 *  Call it after the trust values which make the identity eligible for fetching have been
	 *  set: Score computation may call markForRefetch() and thus change the state. */
	public static void forceEditionAndFetchState(WebOfTrust wot, Identity identity, long edition,
			FetchState state) {
		synchronized(wot) {
			identity.forceSetEdition(edition);
			identity.forceSetCurrentEditionFetchState(state);
			storeAndCommit(wot, identity);
		}
	}

	/** Calls the protected Identity.storeAndCommit(), which exists on both branches. */
	public static void storeAndCommit(WebOfTrust wot, Identity identity) {
		synchronized(wot) {
		synchronized(Persistent.transactionLock(wot.getDatabase())) {
			try {
				Method m = Identity.class.getDeclaredMethod("storeAndCommit");
				m.setAccessible(true);
				m.invoke(identity);
			} catch(InvocationTargetException e) {
				Throwable cause = e.getCause();
				if(cause instanceof RuntimeException)
					throw (RuntimeException)cause;
				throw new RuntimeException(cause);
			} catch(NoSuchMethodException e) {
				throw new RuntimeException(e);
			} catch(IllegalAccessException e) {
				throw new RuntimeException(e);
			}
		}
		}
	}

	/**
	 * Deterministic syntactically valid identity request URI, for tests which need more
	 * identities than {@link Keys} has. The keys are hashes of the index, they are not real key
	 * pairs, so such identities can be referenced and stored but never be inserted. */
	public static String syntheticRequestURI(int index) {
		try {
			MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
			byte[] routingKey = sha256.digest(("WoT TNR routing key " + index).getBytes(UTF8));
			byte[] cryptoKey = sha256.digest(("WoT TNR crypto key " + index).getBytes(UTF8));
			return "USK@" + Base64.encode(routingKey) + "," + Base64.encode(cryptoKey)
			     + ",AQACAAE/WebOfTrust/0";
		} catch(NoSuchAlgorithmException e) {
			throw new RuntimeException(e);
		}
	}

}
