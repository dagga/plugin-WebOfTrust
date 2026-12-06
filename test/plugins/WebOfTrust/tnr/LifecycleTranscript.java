/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.TreeMap;
import java.util.TreeSet;

import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.introduction.IntroductionPuzzleStore;

/**
 * Executes a sequence of steps upon a {@link WebOfTrust} and records the state of the database
 * after each step as deterministic text, for comparison with a golden file by the
 * non-regression tests (TNR).
 *
 * Per step it records:
 * - the {@link CanonicalDump} (identities, trusts, scores) without absolute dates,
 * - the dates of identities, trusts and scores as RELATIONS to the dates before the step,
 *   see {@link #relation(Date, String, Map)},
 * - the IdentityFetcher commands stored for each identity ever seen,
 * - the amount of introduction puzzles,
 * - the messages logged at level ERROR during the step (if an {@link ErrorLogRecorder} is given),
 * - the exception thrown by the step, if any: The transcript continues so the state after a
 *   failure is pinned as well.
 *
 * To make the date relations observable, before each step it waits until the clock is after all
 * dates in the database and then until it is after the start time of the step: Dates set during
 * the step are thus strictly after the start of the step and all others are not.
 *
 * Identity IDs are replaced by readable aliases, see {@link #alias(String, String)}. */
public final class LifecycleTranscript {

	public interface Step {
		void run() throws Exception;
	}

	private final WebOfTrust mWoT;

	private final ErrorLogRecorder mErrors;

	private final StringBuilder mOut = new StringBuilder();

	/** Key = identity ID, value = alias. */
	private final Map<String, String> mAliases = new LinkedHashMap<String, String>();

	/** IDs of all identities seen so far, for listing their fetcher commands. */
	private final TreeSet<String> mSeenIDs = new TreeSet<String>();

	/** Key = object key (e.g. "I id"), value = (field name -> date) as of the end of the previous
	 *  step. Objects which were deleted are kept. */
	private final Map<String, Map<String, Date>> mPreviousDates
		= new TreeMap<String, Map<String, Date>>();

	private Date mStepStart;

	private int mStepNumber = 0;

	public LifecycleTranscript(WebOfTrust wot, ErrorLogRecorder errors) {
		mWoT = wot;
		mErrors = errors;
	}

	/** Replaces the given identity ID by "{alias}" in the transcript. */
	public LifecycleTranscript alias(String id, String alias) {
		mAliases.put(id, "{" + alias + "}");
		return this;
	}

	/** Executes the step and records the state afterwards. Exceptions and errors thrown by the
	 *  step are recorded, not propagated. */
	public void step(String title, Step step) throws InterruptedException {
		waitUntilAfter(getLatestDate());
		mStepStart = new Date(System.currentTimeMillis());
		waitUntilAfter(mStepStart);

		String thrown = null;
		try {
			step.run();
		} catch(Throwable t) {
			thrown = t.getClass().getName() + ": " + firstLine(t.getMessage());
		}

		++mStepNumber;
		mOut.append("=== ").append(mStepNumber).append(". ").append(title).append('\n');
		if(thrown != null)
			mOut.append("THREW: ").append(thrown).append('\n');
		record();
		mOut.append('\n');
	}

	/** Appends a free text line, e.g. the result of a query. */
	public void note(String line) {
		mOut.append("NOTE: ").append(line).append('\n');
	}

	public String getText() {
		String result = mOut.toString();
		for(Entry<String, String> e : mAliases.entrySet())
			result = result.replace(e.getKey(), e.getValue());
		return result;
	}

	private void record() {
		synchronized(mWoT) {
			mOut.append(new CanonicalDump().dump(mWoT));

			Map<String, Map<String, Date>> current = getCurrentDates();
			List<String> lines = new ArrayList<String>();
			for(Entry<String, Map<String, Date>> object : current.entrySet()) {
				Map<String, Date> previous = mPreviousDates.get(object.getKey());
				StringBuilder line = new StringBuilder(object.getKey());
				for(Entry<String, Date> field : object.getValue().entrySet()) {
					line.append(' ').append(field.getKey()).append('=')
					    .append(relation(field.getValue(), field.getKey(), previous));
				}
				lines.add(line.toString());
			}
			Collections.sort(lines);
			mOut.append("# Dates (").append(lines.size()).append(")\n");
			for(String line : lines)
				mOut.append(line).append('\n');
			mPreviousDates.putAll(current);

			for(Identity i : mWoT.getAllIdentities())
				mSeenIDs.add(i.getID());
			mOut.append("# IdentityFetcher commands\n");
			for(String id : mSeenIDs) {
				List<String> commands = Compat.getIdentityFetcherCommands(mWoT, id);
				mOut.append(id).append(' ')
				    .append(commands != null ? commands.toString() : "unavailable").append('\n');
			}

			IntroductionPuzzleStore store = mWoT.getIntroductionPuzzleStore();
			synchronized(store) {
				mOut.append("# Introduction puzzles: own unsolved=")
				    .append(store.getOwnCatpchaAmount(false))
				    .append(" own solved=").append(store.getOwnCatpchaAmount(true))
				    .append(" non-own unsolved=").append(store.getNonOwnCaptchaAmount(false))
				    .append(" total=").append(store.getTotalPuzzleAmount()).append('\n');
			}
		}

		if(mErrors != null) {
			List<String> errors = mErrors.takeMessages();
			mOut.append("# Logged errors (").append(errors.size()).append(")\n");
			for(String e : errors)
				mOut.append(e).append('\n');
		}
	}

	/**
	 * @return
	 * - "epoch" if the date is Date(0), i.e. "never",
	 * - "unchanged" if it equals the value of the same field of the same object before the step,
	 * - "new" if it was set during the step, i.e. it is after the start of the step,
	 * - "=previous.FIELD" if it equals the value of another field of the same object before the
	 *   step,
	 * - "old" if it is before the step but no relation to the previous dates was found. */
	private String relation(Date d, String field, Map<String, Date> previous) {
		if(d == null)
			return "null";
		if(d.getTime() == 0)
			return "epoch";
		if(previous != null && d.equals(previous.get(field)))
			return "unchanged";
		if(d.after(mStepStart))
			return "new";
		if(previous != null) {
			for(Entry<String, Date> p : previous.entrySet()) {
				if(d.equals(p.getValue()))
					return "=previous." + p.getKey();
			}
		}
		return "old";
	}

	private Map<String, Map<String, Date>> getCurrentDates() {
		Map<String, Map<String, Date>> result = new TreeMap<String, Map<String, Date>>();
		synchronized(mWoT) {
			for(Identity i : mWoT.getAllIdentities()) {
				Map<String, Date> d = new TreeMap<String, Date>();
				d.put("added", i.getAddedDate());
				d.put("lastChanged", i.getLastChangeDate());
				d.put("lastFetched", i.getLastFetchedDate());
				if(i instanceof OwnIdentity)
					d.put("lastInserted", ((OwnIdentity)i).getLastInsertDate());
				result.put("I " + i.getID(), d);
			}
			for(Trust t : mWoT.getAllTrusts()) {
				Map<String, Date> d = new TreeMap<String, Date>();
				d.put("created", t.getDateOfCreation());
				d.put("lastChanged", t.getDateOfLastChange());
				result.put("T " + t.getTruster().getID() + " -> " + t.getTrustee().getID(), d);
			}
			for(Score s : mWoT.getAllScores()) {
				Map<String, Date> d = new TreeMap<String, Date>();
				d.put("created", s.getCreationDate());
				d.put("lastChanged", s.getDateOfLastChange());
				result.put("S " + s.getTruster().getID() + " -> " + s.getTrustee().getID(), d);
			}
		}
		return result;
	}

	private Date getLatestDate() {
		long latest = 0;
		for(Map<String, Date> dates : getCurrentDates().values()) {
			for(Date d : dates.values()) {
				if(d != null)
					latest = Math.max(latest, d.getTime());
			}
		}
		return new Date(latest);
	}

	/** Waits until the current time is after the given date. Based on
	 *  DateUtil.waitUntilCurrentTimeUTCIsAfter() of the IdentityFetcher rewrite branch. */
	public static void waitUntilAfter(Date date) throws InterruptedException {
		for(long now = System.currentTimeMillis(); now <= date.getTime();
				now = System.currentTimeMillis()) {
			Thread.sleep(Math.max(1, date.getTime() - now));
		}
	}

	private static String firstLine(String s) {
		if(s == null)
			return "null";
		int newline = s.indexOf('\n');
		return newline >= 0 ? s.substring(0, newline) : s;
	}

}
