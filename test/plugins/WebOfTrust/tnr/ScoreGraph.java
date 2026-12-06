/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.exceptions.NotInTrustTreeException;

/**
 * A fixed trust graph of 30 identities, 2 of them {@link OwnIdentity}s, for the Score
 * non-regression tests (TNR). It is designed to hit all cases of the Score computation:
 *
 * - every rank from 0 to 7 and thus every capacity step (100, 40, 16, 6, 2, 1, 1, 1): the chain
 *   S -> R2 -> R3 -> R4 -> R5 -> R6 -> R7, where S is a "seed" trusted by the own identity O1.
 * - trust values -100, -50, -10, -4, -1, 0, 1, 2, 3, 4, 50, 75, 80, 100.
 * - loops: L1 -> L2 -> L3 -> L1, and R6 -> R2 (a distrust back to the start of the chain).
 * - the distrust cases of WoTTest.testMalicious(): M1, M2, M3 are distrusted by S and distrust
 *   A and B, which must not lower their Scores as M* have capacity 0.
 * - the tree owner's own decision overriding the others: O1 distrusts N which S trusts,
 *   O1 gives 0 to Z0 which A trusts, B distrusts A which O1 trusts.
 * - identities without rank: H is only trusted by the distrusted M1 and by N, T is only trusted by
 *   P and Z0 which received only 0 trust (like after solving an introduction puzzle).
 * - an identity without any trust: I.
 * - own identities trusting each other: O1 trusts O2, O2 distrusts O1, a non-own identity X
 *   trusts both own identities.
 * - two trust trees with different views: O2 trusts F which O1 distrusts.
 *
 * The identities use fixed keys, generated once with
 * {@code InsertableClientSSK.createRandom(new DummyRandomSource(0x574F54), "")}, so their IDs and
 * thus the golden files are stable. */
public final class ScoreGraph {

	/** Insert URIs of the {@link OwnIdentity}s. */
	public static final Map<String, String> OWN = new LinkedHashMap<String, String>();

	/** Request URIs of the non-own {@link Identity}s. */
	public static final Map<String, String> OTHERS = new LinkedHashMap<String, String>();

	/** The trusts of the graph, in the canonical order in which {@link #build(WebOfTrust)}
	 *  sets them. */
	public static final List<Edge> EDGES = new ArrayList<Edge>();

	public static final class Edge {
		public final String truster;
		public final String trustee;
		public final byte value;

		Edge(String truster, String trustee, int value) {
			this.truster = truster;
			this.trustee = trustee;
			this.value = (byte)value;
		}

		@Override public String toString() {
			return truster + " -> " + trustee + " value=" + value;
		}
	}

	static {
		OWN.put("O1", "SSK@VUidQRTt7r895eUx5iAp17nEAhR30I5BKMb23xsTA4I,fN54qCLN14DGLXJ603aBWL8Y5aKUASFC-kkqCiNlFIc,AQECAAE/");
		OWN.put("O2", "SSK@IY~dqk2ZG3m9P0pVNZxla9oq70FfTOJMSKqMfkB540I,9zk~o4D3neBJ1nBe8vvdkx6H2XL1FRFJvKPYXb7VAGo,AQECAAE/");

		other("S",  "b1HiJZ~tx75w0HL5qZ5bmZMt8wWZ5znyR6hRes9gYwU,Ubd601wCCN8A1H2EEmsOoz3EE2X-fGXzUVoifHy3Ih4");
		other("A",  "mNQqT-SK0zUZir0-IwWao6obSMCK66H8S51L6jHFpZQ,eE8OIKjO4hBdtveIvc7Z0bcb5OqYcHpoMwde4YgFvgo");
		other("B",  "d596nLI1AFgV~t~yiHspj9O5YG-p-n2dNBRPpqm3uRY,laWGs-VtmXBf-teoL0E0iSZ6ZA~yJw7NAEjEYIQgeVA");
		other("C",  "kEnKkrNCGZG-AYT-r~Q4kRAxmeQuI~-KbJVQs5RHiDQ,ybGFCN1lahQtYbe9UpuWESBa0HFmSRyayKAL02J9D0w");
		other("D",  "T6r2PFemCrnoVceuNSRcBc8XagFxfxyr-l5-pcrh3~E,XAwdEZLLYPW2c0zr3SJlettYxwjyZY-tD1sLSzcoSXY");
		other("R2", "yLToG6yqrK8YKnyNpo319cIuCn39qdBNHHcFFnFmWlQ,t7EYzRcvA-WjIOTOiaPaCtzBbFSBKCxDM9esSj7aAFU");
		other("R3", "I8XDImNV2y1x-4uG0rIVs0fVCKiJXLqYNI3fIiiQ4j8,VMhshbUwuheMpKcSVNhbrGH0rXTHTNYw6jEzZLCtjeM");
		other("R4", "HhHk2cENQe3GIhgQjF3NIh~QvQSSldiOx~~zShrYWDM,adcWGx-5RtkSkq9QcsrK-Gt2Mu3kKmsR0fXPtm5YM-c");
		other("R5", "DKrW6Df3ZqBomUREjIaXpeCNN8FWjRuQc~up840W1tc,z7OJkOORfktxWPaREPK72pHKZznZcWtu7Memu8SVRHU");
		other("R6", "elW61IZvNgmdw57iT4e0f38untC7xVGhQFvrYsyNxCw,O8K5bqSSwJcQF1j8la9YGkK6HbR2ZXU7G-UhGt1h8FY");
		other("R7", "nKalgNlcrSDeVGrpm2DbodN~4vVHc44f0G8U3Cvmn64,J81g8Mzlva6x9TBCLDdiVdZl6RxOkliq0Fr5UFng8UM");
		other("M1", "g0LlLFaa-EXuEB3swAc6bBRuuo1lK7d18Y1T2srFi7c,88Dtx6B0~dDLRyJJqbTLuLtgK3BGty8T7~0QXj82JaM");
		other("M2", "DGV-LuyivfRafzF60vm1MwQiBnbk2D~Y1ycWnzsod-w,LMaBTkGdYJGPfCm278A8cdF4X54ZykNCtuGzabEtfLI");
		other("M3", "D0vj95c9w5~OzroVhCWc4zOnudos6vwQbtdIq5fRcV4,yHFoMPrw2UGbH7hqCxNGWLPXdmCmq-DxApFzP6etBF8");
		other("Z0", "Uz1JasFXb4QDJtMZ8zKebISbXSRscRtxPDSHyDxf9DM,PcUIcL34FFlEPp7tm37-drJK1A2qN1spCGEm-Ya9YS0");
		other("N",  "qBUr5~ULm54W4YKvBiEbQta6qoWScXpeV8Gx80Q9OuM,TTB9AYodgVxzmp9n~JWTFK6m3pZ9OVT8VdLMFzaN0Uo");
		other("L1", "x6y2MPjN59~zmRMnQKX~kw791GG6HmicqE7LggZPe0Y,iwHHmx0OtW2r9ktKoF1ZLK~xcFUtOHRHZNcVKbYd-nY");
		other("L2", "5~zGVjqZKVXa62Jm68cqz50CIemtWAiO3WhIF0bFpVw,jnd9yN7-1WCf6MZ3YiVscfXSMSgFoHHs6LsXyrcRv6Y");
		other("L3", "FB-1vFcLpsJFd0OyUt4Glh8R-lRt-I0UDwikaMlaTI4,78I5sFSUKMcZdZzWh8Q~DpX34NFookMzljn8G1HntLA");
		other("H",  "HB~L1Tp3ZKfFEqqc7obNhepRHRf3pKd3agru78tHgps,Ln5cZrN~R~SWCrYRWjw-UOdtT5KT08lY1qoDXKpBIRk");
		other("I",  "eaLe064AfhaieVZzIG6K-OL928Tm2R0gehoIliD1qR4,Wg~e5MkDyNKtuNB16IagXp3412-dxVExg4TZYsENlfQ");
		other("P",  "fbl5Yz5v1K9FduZjuIO-iTDJVWhKRhyJDwAcrN5g8gY,32s9t14Oc3i~cf7QkYzsnKoX2OVBxQmMCLkzWBR30UI");
		other("T",  "K-mQe0Al7gN3Xnnhp48i56kRZ3Bee3oj2tAT4DNBlHE,fSV~WLiFhLJI7xb8xuk2XbYO9YCaupBH3Mb5Tys7qdI");
		other("X",  "9-JnIlPQwlRdhLYFom7oQmFh1y~mFRHuiGMlKYfMFxI,5kRX~M5tCpklepZ-1rMi7bMgJkYMwXi5DaZNouzhEfY");
		other("W",  "AW~Ls9efDsRbOrZfEELrVzq-J3ouVCmlU8-iMb4MGEk,WfC-vSC2rAB73-BIEWxOS3~VKXoqq6gGj3xFJ5TTlhI");
		other("Q",  "ErOciqM2UXNJfpyanYXzW~iGMLk6AC5hWw3x2DYI2ig,nhszSnXKsZ8dZik42Xbr2LkmQw9TcWyw88qUDEPzBKY");
		other("E",  "pPb8caRrblJQPAIcUOBhL6MjZ~RcY8p-xeMke9XEnFs,Pi-6KSNDklE8SNE8CqFDNHucqTosvOm7eZ3k5qXeRIc");
		other("F",  "73aVJtIQEyX3K~PNiyvTw7~ddTgDxhKSvZO2KtgIBC8,AsidTL93oadIrnALw6jR1R33Kfiap8UNpJKttKf4BWs");

		// The own identities
		edge("O1", "S", 100);
		edge("O1", "A", 75);
		edge("O1", "N", -50);
		edge("O1", "Z0", 0);
		edge("O1", "F", -100);
		edge("O1", "O2", 100);
		edge("O2", "E", 50);
		edge("O2", "F", 80);
		edge("O2", "O1", -1);
		// The seed
		edge("S", "A", 100);
		edge("S", "B", 100);
		edge("S", "C", 4);
		edge("S", "M1", -100);
		edge("S", "M2", -100);
		edge("S", "M3", -100);
		edge("S", "R2", 100);
		edge("S", "N", 100);
		edge("S", "W", 3);
		// Rank 1 and 2
		edge("A", "C", 2);
		edge("A", "D", 1);
		edge("A", "W", 100);
		edge("A", "L1", 100);
		edge("A", "Z0", 100);
		edge("B", "A", -100);
		edge("B", "D", -10);
		edge("B", "W", -50);
		edge("B", "Q", 4);
		edge("C", "Q", -4);
		edge("C", "P", 0);
		edge("D", "L2", -100);
		// Only 0 trust received: no rank to inherit
		edge("P", "T", 100);
		edge("Z0", "T", 100);
		// Malicious identities
		edge("M1", "A", -100);
		edge("M1", "B", -100);
		edge("M1", "H", 100);
		edge("M2", "A", -100);
		edge("M2", "B", -100);
		edge("M3", "A", -100);
		edge("M3", "B", -100);
		edge("M3", "W", -100);
		edge("N", "H", 50);
		// The chain of ranks 2 to 7
		edge("R2", "R3", 100);
		edge("R3", "R4", 100);
		edge("R4", "R5", 100);
		edge("R5", "R6", 100);
		edge("R6", "R7", 100);
		edge("R6", "R2", -100);
		edge("R7", "W", 100);
		edge("Q", "R5", 2);
		// Loop
		edge("L1", "L2", 100);
		edge("L2", "L3", 100);
		edge("L3", "L1", 100);
		edge("L3", "A", 50);
		// Trusts to own identities
		edge("W", "X", 100);
		edge("X", "O2", 100);
		edge("X", "O1", 100);
		// The second trust tree
		edge("E", "F", -100);
		edge("F", "C", 100);
	}

	private static void other(String label, String keys) {
		OTHERS.put(label, "USK@" + keys + ",AQACAAE/WebOfTrust/0");
	}

	private static void edge(String truster, String trustee, int value) {
		EDGES.add(new Edge(truster, trustee, value));
	}

	/** The identities of one {@link WebOfTrust}, by label. */
	public static final class Identities {
		private final WebOfTrust mWoT;
		private final Map<String, String> mIDs = new TreeMap<String, String>();

		public Identities(WebOfTrust wot) {
			mWoT = wot;
		}

		public boolean exists(String label) {
			return mIDs.containsKey(label);
		}

		/** Creates the identity with the given label, an {@link OwnIdentity} for O1 and O2. */
		public Identity create(String label) throws Exception {
			Identity result;
			if(OWN.containsKey(label)) {
				result = mWoT.createOwnIdentity(new FreenetURI(OWN.get(label)), label, true,
					"TNR");
			} else {
				result = mWoT.addIdentity(OTHERS.get(label));
			}
			mIDs.put(label, result.getID());
			return result;
		}

		/** Creates the identity if it does not exist yet. */
		public Identity get(String label) throws Exception {
			if(!exists(label))
				return create(label);
			return mWoT.getIdentityByID(mIDs.get(label));
		}

		/** Creates all identities which do not exist yet, in the canonical order. */
		public void createMissing() throws Exception {
			for(String label : OWN.keySet())
				get(label);
			for(String label : OTHERS.keySet())
				get(label);
		}

		/** @return Identity ID to label. */
		public Map<String, String> getLabelsByID() {
			Map<String, String> result = new TreeMap<String, String>();
			for(Map.Entry<String, String> e : mIDs.entrySet())
				result.put(e.getValue(), e.getKey());
			return result;
		}
	}

	/** Creates the whole graph in the canonical order: The OwnIdentitys, the other identities,
	 *  then the trusts in the order of {@link #EDGES}, each in its own transaction with an
	 *  incremental Score computation. */
	public static Identities build(WebOfTrust wot) throws Exception {
		Identities ids = new Identities(wot);
		ids.createMissing();
		for(Edge e : EDGES)
			TrustAccess.setTrust(wot, ids.get(e.truster), ids.get(e.trustee), e.value, "TNR");
		return ids;
	}

	/**
	 * A human readable dump of the identities, trust values and Scores of the database, where the
	 * identity IDs are replaced with the labels of this class. Deterministic and sorted.
	 * Does not include the trust comments, the editions and fetch states and the dates, only
	 * what matters for Score computation.
	 *
	 * Sections:
	 * - Identities: label, ID, type.
	 * - Trusts: truster -> trustee and value.
	 * - Scores: as {@link CanonicalDump#dumpScore(Score)}: tree owner -> trustee, value, rank,
	 *   capacity.
	 * - Best: {@link WebOfTrust#getBestScore(Identity)} and
	 *   {@link WebOfTrust#getBestCapacity(Identity)} of each identity, or "none" if it is in no
	 *   trust tree. */
	public static String dump(WebOfTrust wot, Map<String, String> labelsByID) {
		CanonicalDump d = new CanonicalDump();
		StringBuilder out = new StringBuilder();
		synchronized(wot) {
			List<String> identities = new ArrayList<String>();
			List<String> best = new ArrayList<String>();
			for(Identity i : wot.getAllIdentities()) {
				identities.add(label(labelsByID, i.getID()) + " id=" + i.getID() + " type="
					+ (i instanceof OwnIdentity ? "OwnIdentity" : "Identity"));
				String b;
				try {
					b = "bestScore=" + wot.getBestScore(i)
					  + " bestCapacity=" + wot.getBestCapacity(i);
				} catch(NotInTrustTreeException e) {
					b = "none";
				}
				best.add(label(labelsByID, i.getID()) + " " + b);
			}
			appendSection(out, "Identities", identities);

			List<String> trusts = new ArrayList<String>();
			for(Trust t : wot.getAllTrusts()) {
				trusts.add(label(labelsByID, t.getTruster().getID()) + " -> "
					+ label(labelsByID, t.getTrustee().getID()) + " value=" + t.getValue());
			}
			appendSection(out, "Trusts", trusts);

			List<String> scores = new ArrayList<String>();
			for(Score s : wot.getAllScores())
				scores.add(relabel(labelsByID, d.dumpScore(s)));
			appendSection(out, "Scores", scores);

			appendSection(out, "Best", best);
		}
		return out.toString();
	}

	/** @return Only the section "Scores" of {@link #dump(WebOfTrust, Map)}. */
	public static String scoresSection(String dump) {
		int begin = dump.indexOf("# Scores");
		int end = dump.indexOf("# ", begin + 1);
		return dump.substring(begin, end);
	}

	private static String label(Map<String, String> labelsByID, String id) {
		String label = labelsByID.get(id);
		return label != null ? label : id;
	}

	private static String relabel(Map<String, String> labelsByID, String line) {
		for(Map.Entry<String, String> e : labelsByID.entrySet())
			line = line.replace(e.getKey(), e.getValue());
		return line;
	}

	private static void appendSection(StringBuilder out, String title, List<String> lines) {
		Collections.sort(lines);
		out.append("# ").append(title).append(" (").append(lines.size()).append(")\n");
		for(String line : lines)
			out.append(line).append('\n');
	}

}
