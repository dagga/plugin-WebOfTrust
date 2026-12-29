/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.TreeMap;

import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.DatabaseListener;

/**
 * A compact copy of all {@link Trust}s and {@link Score}s in memory, for the incremental Score
 * computation of {@link WebOfTrust#updateScoresWithoutCommit(Trust, Trust)}: To decide which Scores
 * a changed Trust affects, it must walk large parts of the graph. Doing this with the objects of the
 * database took seconds for each removed Trust, while the lock of WebOfTrust was held. See GitHub
 * issue #40.
 *
 * <b>The database is the only source of truth.</b> This is filled from it when it is needed for the
 * first time, which takes less than a second. Afterwards the database tells it about each Trust and
 * Score which is stored or deleted, no matter by which code, see {@link DatabaseListener}. So it also
 * contains the uncommitted changes. After a rollback it forgets everything and is filled again.
 * {@link WebOfTrust#computeAllScoresWithoutCommit()} does not use it, and can thus be used to check
 * the results.
 *
 * <b>Memory:</b> About 1.1 MB per 100,000 Trusts, 350 bytes per {@link Identity}, and 9 bytes per
 * Identity and {@link OwnIdentity}. So 11 MB for 21,000 identities with 370,000 Trusts and one
 * OwnIdentity. The identities are represented by {@link Node}s, not by the objects of the database,
 * as these need much more.
 *
 * <b>Synchronization:</b> The lock {@link Persistent#transactionLock(Database)} must be held for all
 * functions. The database is only changed and rolled back while holding it, too. */
final class TrustGraph implements DatabaseListener {

	/** An {@link Identity} which gave or received a {@link Trust} or has a {@link Score}. */
	static final class Node {
		/** {@link Identity#getID()} */
		final String id;

		/** For the arrays of {@link Tree}. */
		private final int mIndex;

		private final Edges mGiven = new Edges();

		private final Edges mReceived = new Edges();

		private Node(String id, int index) {
			this.id = id;
			mIndex = index;
		}
	}

	/** The given or received {@link Trust}s of an identity, in no particular order: Where the order
	 *  matters for clients, {@link WebOfTrust#getGivenTrusts(Identity)} must be used. */
	private static final class Edges {
		/** The other identity of each Trust. */
		Node[] mNodes = new Node[4];

		/** {@link Trust#getValue()} */
		byte[] mValues = new byte[4];

		int mSize = 0;

		void add(Node node, byte value) {
			if(mSize == mNodes.length) {
				final int newLength = mSize + mSize / 2;
				mNodes = Arrays.copyOf(mNodes, newLength);
				mValues = Arrays.copyOf(mValues, newLength);
			}
			mNodes[mSize] = node;
			mValues[mSize] = value;
			++mSize;
		}

		/** @return -1 if there is no Trust from or to the given identity. */
		int indexOf(Node node) {
			for(int i = 0; i < mSize; ++i) {
				if(mNodes[i] == node)
					return i;
			}
			return -1;
		}

		void remove(Node node) {
			final int index = indexOf(node);
			if(index == -1)
				return;
			--mSize;
			mNodes[index] = mNodes[mSize];
			mValues[index] = mValues[mSize];
			mNodes[mSize] = null;
		}

		/** @return The IDs and values. */
		String[] toSortedArray() {
			final String[] result = new String[mSize];
			for(int i = 0; i < mSize; ++i)
				result[i] = mNodes[i].id + ' ' + mValues[i];
			Arrays.sort(result);
			return result;
		}
	}

	/** The {@link Score}s in the trust tree of an {@link OwnIdentity}. */
	static final class Tree {
		private static final int NO_SCORE = Integer.MIN_VALUE;

		private final Node mOwner;

		// The index of these arrays is Node.mIndex. They may be shorter than the number of the nodes.

		/** {@link Score#getRank()}, or {@link #NO_SCORE}. */
		private int[] mRanks = new int[0];

		private int[] mValues = new int[0];

		private byte[] mCapacities = new byte[0];

		private int mScoreCount = 0;

		private Tree(Node owner) {
			mOwner = owner;
		}

		boolean hasScore(Node trustee) {
			return trustee.mIndex < mRanks.length && mRanks[trustee.mIndex] != NO_SCORE;
		}

		/** @return {@link Score#getRank()}, or -1 if there is no Score. */
		int getRank(Node trustee) {
			return hasScore(trustee) ? mRanks[trustee.mIndex] : -1;
		}

		/** @return {@link Score#getScore()}, or 0 if there is no Score. */
		int getValue(Node trustee) {
			return hasScore(trustee) ? mValues[trustee.mIndex] : 0;
		}

		/** @return {@link Score#getCapacity()}, or 0 if there is no Score. */
		int getCapacity(Node trustee) {
			return hasScore(trustee) ? mCapacities[trustee.mIndex] : 0;
		}

		/** @return {@link Score#getID()}, whether there is a Score or not. */
		String getScoreID(Node trustee) {
			return mOwner.id + '@' + trustee.id;
		}

		private void put(Node trustee, int value, int rank, int capacity) {
			final int oldLength = mRanks.length;
			if(trustee.mIndex >= oldLength) {
				final int newLength = trustee.mIndex + trustee.mIndex / 8 + 16;
				mRanks = Arrays.copyOf(mRanks, newLength);
				Arrays.fill(mRanks, oldLength, newLength, NO_SCORE);
				mValues = Arrays.copyOf(mValues, newLength);
				mCapacities = Arrays.copyOf(mCapacities, newLength);
			}
			if(!hasScore(trustee))
				++mScoreCount;
			mRanks[trustee.mIndex] = rank;
			mValues[trustee.mIndex] = value;
			mCapacities[trustee.mIndex] = (byte)capacity;
		}

		private void remove(Node trustee) {
			if(!hasScore(trustee))
				return;
			mRanks[trustee.mIndex] = NO_SCORE;
			--mScoreCount;
		}
	}

	private final Database mDB;

	/** Key = {@link Identity#getID()}. Null if the database was not read yet or was rolled back. An
	 *  identity stays contained when it is deleted, which practically never happens. */
	private HashMap<String, Node> mNodes = null;

	/** Key = {@link Identity#getID()} of the {@link OwnIdentity}. */
	private final TreeMap<String, Tree> mTrees = new TreeMap<>();

	/** The caller must pass this to {@link Database#addListener(DatabaseListener)}. */
	TrustGraph(Database db) {
		mDB = db;
	}

	Node getNode(Identity identity) {
		loadIfNeeded();
		return getNode(identity.getID());
	}

	/** Same as getNode(trust.getTrustee()), but does not read the {@link Identity} from the database. */
	Node getTrustee(Trust trust) {
		loadIfNeeded();
		return getNodes(trust.getID())[1];
	}

	Tree getTree(OwnIdentity treeOwner) {
		loadIfNeeded();
		return getTree(getNode(treeOwner.getID()));
	}

	private Node getNode(String id) {
		Node result = mNodes.get(id);
		if(result == null) {
			result = new Node(id, mNodes.size());
			mNodes.put(id, result);
		}
		return result;
	}

	/** @param id {@link Trust#getID()} or {@link Score#getID()}
	 *  @return The truster and the trustee. */
	private Node[] getNodes(String id) {
		final int separator = id.indexOf('@');
		return new Node[] {
			getNode(id.substring(0, separator)), getNode(id.substring(separator + 1)) };
	}

	private Tree getTree(Node treeOwner) {
		Tree result = mTrees.get(treeOwner.id);
		if(result == null) {
			result = new Tree(treeOwner);
			mTrees.put(treeOwner.id, result);
		}
		return result;
	}

	private void loadIfNeeded() {
		if(mNodes != null)
			return;

		mNodes = new HashMap<>();
		try {
			mDB.readFields(Trust.class, fields -> {
				final Node[] nodes = getNodes((String)fields[0]);
				nodes[0].mGiven.add(nodes[1], (Byte)fields[1]);
				nodes[1].mReceived.add(nodes[0], (Byte)fields[1]);
			}, "mID", "mValue");

			mDB.readFields(Score.class, fields -> {
				final Node[] nodes = getNodes((String)fields[0]);
				getTree(nodes[0]).put(nodes[1], (Integer)fields[1], (Integer)fields[2],
					(Integer)fields[3]);
			}, "mID", "mValue", "mRank", "mCapacity");
		} catch(RuntimeException | Error e) {
			clear(); // Don't use an incomplete graph.
			throw e;
		}
	}

	@Override public void beforeStore(Object object) {
		if(mNodes == null)
			return;

		if(object instanceof Trust) {
			final Trust trust = (Trust)object;
			final Node[] nodes = getNodes(trust.getID());
			final Node truster = nodes[0];
			final Node trustee = nodes[1];
			final byte value = trust.getValue();
			// Not the received ones: The popular identities receive many thousands.
			final int i = truster.mGiven.indexOf(trustee);
			if(i == -1) {
				truster.mGiven.add(trustee, value);
				trustee.mReceived.add(truster, value);
			} else if(truster.mGiven.mValues[i] != value) {
				truster.mGiven.mValues[i] = value;
				trustee.mReceived.mValues[trustee.mReceived.indexOf(truster)] = value;
			}
		} else if(object instanceof Score) {
			final Score score = (Score)object;
			final Node[] nodes = getNodes(score.getID());
			getTree(nodes[0]).put(nodes[1], score.getScore(), score.getRank(), score.getCapacity());
		}
	}

	@Override public void beforeDelete(Object object) {
		if(mNodes == null || !(object instanceof Trust || object instanceof Score))
			return;

		final Node[] nodes = getNodes(((Persistent)object).getID());
		final Node truster = nodes[0];
		final Node trustee = nodes[1];
		if(object instanceof Trust) {
			truster.mGiven.remove(trustee);
			trustee.mReceived.remove(truster);
		} else {
			final Tree tree = getTree(truster);
			tree.remove(trustee);
			if(tree.mScoreCount == 0) // The OwnIdentity was probably deleted.
				mTrees.remove(tree.mOwner.id);
		}
	}

	@Override public void afterRollback() {
		clear();
	}

	/** Forgets everything. It will be read from the database again when it is needed. */
	void clear() {
		mNodes = null;
		mTrees.clear();
	}

	/** Same as the value of {@link Trust}, but null if there is none. */
	private static Byte getTrustValue(Node truster, Node trustee) {
		final boolean useGiven = truster.mGiven.mSize < trustee.mReceived.mSize;
		final Edges edges = useGiven ? truster.mGiven : trustee.mReceived;
		final int i = edges.indexOf(useGiven ? trustee : truster);
		return i != -1 ? edges.mValues[i] : null;
	}

	/**
	 * Computes {@link Score#getScore()} of the trustee from the received {@link Trust}s and from the
	 * capacities of the trusters in the tree.
	 *
	 * @return Integer.MAX_VALUE if the trustee is the tree owner. */
	static int computeValue(Tree tree, Node trustee) {
		if(trustee == tree.mOwner)
			return Integer.MAX_VALUE;

		// The decision of the tree owner overrides the ones of the others.
		final Byte ownerTrust = getTrustValue(tree.mOwner, trustee);
		if(ownerTrust != null)
			return ownerTrust;

		int value = 0;
		final Edges received = trustee.mReceived;
		for(int i = 0; i < received.mSize; ++i)
			value += (received.mValues[i] * tree.getCapacity(received.mNodes[i])) / 100;
		return value;
	}

	/**
	 * Computes {@link Score#getRank()} of the trustee from the received {@link Trust}s and from the
	 * current ranks of the trusters in the tree:
	 * - The rank of the tree owner is the one of its Score.
	 * - If the tree owner trusts the trustee, only this Trust counts: This ensures that others cannot
	 *   overpower the decision of the tree owner.
	 * - Trusters without a rank or with an infinite one are ignored.
	 * - The trustee gets the lowest rank of its trusters plus 1. For this, only Trusts &gt; 0 count.
	 * - If there are none, but Trusts &lt;= 0, it gets the rank Integer.MAX_VALUE, which means
	 *   infinite: Its Score must exist to show the distrust. 0 is included so identities which have
	 *   only solved introduction puzzles cannot introduce others.
	 *
	 * @return -1 if it has no rank, and thus must have no Score. */
	static int computeRank(Tree tree, Node trustee) {
		if(trustee == tree.mOwner)
			return tree.getRank(trustee);

		final Byte ownerTrust = getTrustValue(tree.mOwner, trustee);
		if(ownerTrust != null) {
			final int ownerRank = tree.getRank(tree.mOwner);
			return !isInheritable(ownerRank) ? -1
				: ownerTrust > 0 ? ownerRank + 1 : Integer.MAX_VALUE;
		}

		int rank = -1;
		final Edges received = trustee.mReceived;
		for(int i = 0; i < received.mSize; ++i) {
			final int trusterRank = tree.getRank(received.mNodes[i]);
			if(!isInheritable(trusterRank))
				continue;
			if(received.mValues[i] > 0) {
				if(rank == -1 || trusterRank + 1 < rank)
					rank = trusterRank + 1;
			} else if(rank == -1)
				rank = Integer.MAX_VALUE;
		}
		return rank;
	}

	/** @return Whether an identity with the given rank can give one to its trustees. */
	static boolean isInheritable(int rank) {
		return rank >= 0 && rank != Integer.MAX_VALUE;
	}


	/** The ranks of all identities in a tree, see {@link #computeAllRanks(Tree)}. */
	static final class Ranks {
		/** Index = {@link Node#mIndex}. */
		private final int[] mRanks;

		private Ranks(int nodeCount) {
			mRanks = new int[nodeCount];
			Arrays.fill(mRanks, -1);
		}

		/** @return Same as {@link TrustGraph#computeRank(Tree, Node)}. */
		int get(Node trustee) {
			return mRanks[trustee.mIndex];
		}
	}

	/**
	 * Computes the ranks of all identities by the rules of {@link #computeRank(Tree, Node)}, but
	 * without using the ranks of the existing Scores, except the one of the tree owner: So the result
	 * is correct even if Trusts were changed since the Scores were computed.
	 *
	 * This is a breadth-first search: The rank is the length of the shortest path of Trusts &gt; 0
	 * from the tree owner. So each Trust is only processed once. */
	Ranks computeAllRanks(Tree tree) {
		final Ranks result = new Ranks(mNodes.size());
		final int[] ranks = result.mRanks;
		final int ownerRank = tree.getRank(tree.mOwner);
		if(!isInheritable(ownerRank))
			return result;

		final ArrayDeque<Node> trusters = new ArrayDeque<>();
		ranks[tree.mOwner.mIndex] = ownerRank;
		final boolean[] isTrusteeOfOwner = new boolean[ranks.length];
		final Edges ownerTrusts = tree.mOwner.mGiven;
		for(int i = 0; i < ownerTrusts.mSize; ++i) {
			final Node trustee = ownerTrusts.mNodes[i];
			isTrusteeOfOwner[trustee.mIndex] = true;
			if(ownerTrusts.mValues[i] > 0) {
				ranks[trustee.mIndex] = ownerRank + 1;
				trusters.add(trustee);
			} else
				ranks[trustee.mIndex] = Integer.MAX_VALUE;
		}

		Node truster;
		while((truster = trusters.poll()) != null) {
			final int rank = ranks[truster.mIndex] + 1;
			final Edges given = truster.mGiven;
			for(int i = 0; i < given.mSize; ++i) {
				final int trustee = given.mNodes[i].mIndex;
				if(isInheritable(ranks[trustee]) || isTrusteeOfOwner[trustee])
					continue;
				if(given.mValues[i] > 0) {
					ranks[trustee] = rank;
					trusters.add(given.mNodes[i]);
				} else
					ranks[trustee] = Integer.MAX_VALUE;
			}
		}
		return result;
	}

	/**
	 * For debugging: Compares this with the database.
	 *
	 * @return True if the content is the same, or if this is empty because it was not needed yet. */
	boolean isSameAsDatabase() {
		if(mNodes == null)
			return true;

		final TrustGraph expected = new TrustGraph(mDB);
		expected.loadIfNeeded();
		return toMap().equals(expected.toMap());
	}

	/** Only for unit tests.
	 *  @return The IDs and values of the {@link Trust}s which the identity gives. */
	String[] getGivenTrusts(Identity truster) {
		return getNode(truster).mGiven.toSortedArray();
	}

	/** @return Key = ID of an identity, value = its given and received Trusts and its Scores. Without
	 *      those which have none, because they may have been deleted. */
	private HashMap<String, String> toMap() {
		final HashMap<String, String> result = new HashMap<>();
		for(Node node : mNodes.values()) {
			final StringBuilder content = new StringBuilder();
			for(String trustee : node.mGiven.toSortedArray())
				content.append(" trusts ").append(trustee);
			for(String truster : node.mReceived.toSortedArray())
				content.append(" trusted by ").append(truster);
			for(Tree tree : mTrees.values()) {
				if(tree.hasScore(node)) {
					content.append(" Score of ").append(tree.mOwner.id).append(' ')
						.append(tree.getValue(node)).append(' ').append(tree.getRank(node))
						.append(' ').append(tree.getCapacity(node));
				}
			}
			if(content.length() != 0)
				result.put(node.id, content.toString());
		}
		return result;
	}

}
