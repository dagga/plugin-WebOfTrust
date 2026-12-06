/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.WebOfTrust;

/**
 * Builds identity XML files in the format of XMLTransformer.exportOwnIdentity() (XML format
 * version 1) and feeds them to XMLTransformer.importIdentity(), which is what happens when the
 * IdentityFetcher has fetched an edition of an identity.
 * Lets the non-regression tests (TNR) craft trust lists with arbitrary edition hints. */
public final class IdentityXml {

	private static final Charset UTF8 = Charset.forName("UTF-8");

	private final String mName;
	private final boolean mPublishesTrustList;
	private final List<String> mContexts = new ArrayList<String>();
	private final List<String[]> mProperties = new ArrayList<String[]>();
	private final List<String[]> mTrusts = new ArrayList<String[]>();

	public IdentityXml(String name, boolean publishesTrustList) {
		mName = name;
		mPublishesTrustList = publishesTrustList;
	}

	public IdentityXml context(String name) {
		mContexts.add(name);
		return this;
	}

	public IdentityXml property(String name, String value) {
		mProperties.add(new String[] { name, value });
		return this;
	}

	/**
	 * @param trusteeRequestURI Any request URI of the trustee, its edition is replaced.
	 * @param editionHint The edition put into the URI, i.e. the edition hint. May be -1. */
	public IdentityXml trust(String trusteeRequestURI, long editionHint, int value,
			String comment) {
		mTrusts.add(new String[] { uriWithEdition(trusteeRequestURI, editionHint),
			Integer.toString(value), comment });
		return this;
	}

	public String toXml() {
		StringBuilder s = new StringBuilder();
		s.append("<?xml version=\"1.1\" encoding=\"UTF-8\" standalone=\"no\"?>\n");
		s.append("<WebOfTrust Version=\"1\">\n");
		s.append("<Identity Name=\"").append(escape(mName)).append("\" PublishesTrustList=\"")
		 .append(mPublishesTrustList).append("\" Version=\"1\">\n");
		for(String c : mContexts)
			s.append("<Context Name=\"").append(escape(c)).append("\"/>\n");
		for(String[] p : mProperties) {
			s.append("<Property Name=\"").append(escape(p[0])).append("\" Value=\"")
			 .append(escape(p[1])).append("\"/>\n");
		}
		if(mPublishesTrustList) {
			s.append("<TrustList>\n");
			for(String[] t : mTrusts) {
				s.append("<Trust Comment=\"").append(escape(t[2])).append("\" Identity=\"")
				 .append(escape(t[0])).append("\" Value=\"").append(t[1]).append("\"/>\n");
			}
			s.append("</TrustList>\n");
		}
		s.append("</Identity>\n");
		s.append("</WebOfTrust>\n");
		return s.toString();
	}

	/** Imports this XML as the given edition of the identity with the given request URI, like the
	 *  IdentityFileProcessor does after the IdentityFetcher fetched it. */
	public void importAs(WebOfTrust wot, String publisherRequestURI, long edition) {
		try {
			FreenetURI uri = new FreenetURI(uriWithEdition(publisherRequestURI, edition));
			InputStream in = new ByteArrayInputStream(toXml().getBytes(UTF8));
			wot.getXMLTransformer().importIdentity(uri, in);
		} catch(MalformedURLException e) {
			throw new RuntimeException(e);
		}
	}

	/** @return The given USK request URI normalized to document name "WebOfTrust" with the given
	 *  edition. */
	public static String uriWithEdition(String requestURI, long edition) {
		try {
			return new FreenetURI(requestURI).setKeyType("USK").setDocName("WebOfTrust")
				.setSuggestedEdition(edition).setMetaString(null).toString();
		} catch(MalformedURLException e) {
			throw new RuntimeException(e);
		}
	}

	private static String escape(String s) {
		return s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
			.replace(">", "&gt;");
	}

}
