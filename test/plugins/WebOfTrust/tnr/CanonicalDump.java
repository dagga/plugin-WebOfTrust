/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeMap;

import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;

/**
 * Produces a deterministic, sorted, human readable text representation of the contents of a
 * {@link WebOfTrust} database: its {@link Identity}s, {@link Trust}s and {@link Score}s.
 *
 * Used by the non-regression tests (TNR) to compare a database against a golden file or against
 * another database: Two databases with equal dumps are equal as far as the TNR are concerned.
 *
 * Not included because they are random or differ on every run: VersionIDs, the dates (unless
 * {@link #withDates()} is used), the insert URIs of {@link OwnIdentity}s (they are secret).
 *
 * To keep the dump comparable between branch "next" and the IdentityFetcher rewrite branch,
 * use {@link Compat} for any getter whose name differs. */
public final class CanonicalDump {

	private boolean mWithDates = false;

	/** Also dump the dates. Only useful if the test controls them. */
	public CanonicalDump withDates() {
		mWithDates = true;
		return this;
	}

	public String dump(WebOfTrust wot) {
		StringBuilder out = new StringBuilder();
		synchronized(wot) {
			List<String> identities = new ArrayList<String>();
			for(Identity i : wot.getAllIdentities())
				identities.add(dumpIdentity(i));
			appendSection(out, "Identities", identities);

			List<String> trusts = new ArrayList<String>();
			for(Trust t : wot.getAllTrusts())
				trusts.add(dumpTrust(t));
			appendSection(out, "Trusts", trusts);

			List<String> scores = new ArrayList<String>();
			for(Score s : wot.getAllScores())
				scores.add(dumpScore(s));
			appendSection(out, "Scores", scores);
		}
		return out.toString();
	}

	public String dumpIdentity(Identity i) {
		StringBuilder s = new StringBuilder();
		s.append(i.getID());
		s.append(" type=").append(i instanceof OwnIdentity ? "OwnIdentity" : "Identity");
		s.append(" nickname=").append(quote(i.getNickname()));
		s.append(" publishesTrustList=").append(i.doesPublishTrustList());
		s.append(" rawEdition=").append(Compat.getRawEdition(i));
		s.append(" fetchState=").append(i.getCurrentEditionFetchState());
		s.append(" latestEditionHint=").append(i.getLatestEditionHint());

		List<String> contexts = new ArrayList<String>(i.getContexts());
		Collections.sort(contexts);
		s.append(" contexts=").append(contexts);

		Map<String, String> properties = new TreeMap<String, String>(i.getProperties());
		s.append(" properties=").append(properties);

		s.append(" requestURI=").append(i.getRequestURI());

		if(mWithDates) {
			s.append(" added=").append(date(i.getAddedDate()));
			s.append(" lastFetched=").append(date(i.getLastFetchedDate()));
			s.append(" lastChanged=").append(date(i.getLastChangeDate()));
			if(i instanceof OwnIdentity)
				s.append(" lastInserted=").append(date(((OwnIdentity)i).getLastInsertDate()));
		}
		return s.toString();
	}

	public String dumpTrust(Trust t) {
		StringBuilder s = new StringBuilder();
		s.append(t.getTruster().getID()).append(" -> ").append(t.getTrustee().getID());
		s.append(" value=").append(t.getValue());
		s.append(" comment=").append(quote(t.getComment()));
		s.append(" trusterEdition=").append(t.getTrusterEdition());
		if(mWithDates) {
			s.append(" created=").append(date(t.getDateOfCreation()));
			s.append(" lastChanged=").append(date(t.getDateOfLastChange()));
		}
		return s.toString();
	}

	public String dumpScore(Score score) {
		StringBuilder s = new StringBuilder();
		s.append(score.getTruster().getID()).append(" -> ").append(score.getTrustee().getID());
		s.append(" value=").append(score.getValue());
		s.append(" rank=").append(score.getRank());
		s.append(" capacity=").append(score.getCapacity());
		if(mWithDates)
			s.append(" lastChanged=").append(date(score.getDateOfLastChange()));
		return s.toString();
	}

	private static void appendSection(StringBuilder out, String title, List<String> lines) {
		Collections.sort(lines);
		out.append("# ").append(title).append(" (").append(lines.size()).append(")\n");
		for(String line : lines)
			out.append(line).append('\n');
	}

	private static String quote(String s) {
		if(s == null)
			return "null";
		return '"' + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + '"';
	}

	private static String date(Date d) {
		if(d == null)
			return "null";
		SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'");
		f.setTimeZone(TimeZone.getTimeZone("UTC"));
		return f.format(d);
	}

}
