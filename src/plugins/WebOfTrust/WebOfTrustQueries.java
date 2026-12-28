/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import java.net.MalformedURLException;
import java.util.Date;

import plugins.WebOfTrust.Identity.IdentityID;
import plugins.WebOfTrust.Score.ScoreID;
import plugins.WebOfTrust.Trust.TrustID;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.exceptions.DuplicateIdentityException;
import plugins.WebOfTrust.exceptions.DuplicateScoreException;
import plugins.WebOfTrust.exceptions.DuplicateTrustException;
import plugins.WebOfTrust.exceptions.InvalidParameterException;
import plugins.WebOfTrust.exceptions.NotInTrustTreeException;
import plugins.WebOfTrust.exceptions.NotTrustedException;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.introduction.IntroductionPuzzleStore;
import freenet.keys.FreenetURI;

/**
 * The functions of WoT which only read the database. They exist for two databases:
 * - {@link WebOfTrust}: The live one, including the uncommitted changes of a running import.
 * - {@link WebOfTrustSnapshot}: The last commit.
 *
 * Code which only answers a request of a client or user should be written for this class and be
 * executed by {@link WebOfTrust#read(Reader)} or {@link WebOfTrust#readMuch(Reader)}, so it does not wait for a running import.
 *
 * It must lock the object which it got, not the {@link WebOfTrust}, wherever the documentation of a
 * function says "synchronize on this WoT": A snapshot is private to its user, so nobody else holds
 * that lock. But it is the needed one if the database has no snapshots. */
public abstract class WebOfTrustQueries extends WebOfTrustInterface {

	/** See {@link WebOfTrust#read(Reader)}. */
	public interface Reader<R, E extends Exception> {
		/** The objects of the database must not be used after this returns, except for clones. */
		R read(WebOfTrustQueries wot) throws E;
	}

	@Override public abstract Database getDatabase();

	/** @return The store of the puzzles in {@link #getDatabase()}. */
	public abstract IntroductionPuzzleStore getIntroductionPuzzleStore();

	/**
	 * Loads an own or normal identity from the database, querying on its ID.
	 * 
	 * @param id The ID of the identity to load
	 * @return The identity matching the supplied ID.
	 * @throws DuplicateIdentityException if there are more than one identity with this id in the database
	 * @throws UnknownIdentityException if there is no identity with this id in the database
	 */
	public synchronized Identity getIdentityByID(String id) throws UnknownIdentityException {
		final Query query = getDatabase().query();
		query.constrain(Identity.class);
		query.descend("mID").constrain(id);
		final ObjectSet<Identity> result = new Persistent.InitializingObjectSet<Identity>(this, query);
		
		switch(result.size()) {
			case 1: return result.next();
			case 0: throw new UnknownIdentityException(id);
			default: throw new DuplicateIdentityException(id, result.size());
		}  
	}
	
	/**
	 * Gets an OwnIdentity by its ID.
	 * 
	 * @param id The unique identifier to query an OwnIdentity
	 * @return The requested OwnIdentity
	 * @throws UnknownIdentityException if there is now OwnIdentity with that id
	 */
	public synchronized OwnIdentity getOwnIdentityByID(String id) throws UnknownIdentityException {
		final Query query = getDatabase().query();
		query.constrain(OwnIdentity.class);
		query.descend("mID").constrain(id);
		final ObjectSet<OwnIdentity> result = new Persistent.InitializingObjectSet<OwnIdentity>(this, query);
		
		switch(result.size()) {
			case 1: return result.next();
			case 0: throw new UnknownIdentityException(id);
			default: throw new DuplicateIdentityException(id, result.size());
		}  
	}

	/**
	 * Loads an identity from the database, querying on its requestURI (a valid {@link FreenetURI})
	 * 
	 * @param uri The requestURI of the identity
	 * @return The identity matching the supplied requestURI
	 * @throws UnknownIdentityException if there is no identity with this id in the database
	 */
	public Identity getIdentityByURI(FreenetURI uri) throws UnknownIdentityException {
		return getIdentityByID(IdentityID.constructAndValidateFromURI(uri).toString());
	}

	/**
	 * Loads an identity from the database, querying on its requestURI (as String)
	 * 
	 * @param uri The requestURI of the identity which will be converted to {@link FreenetURI} 
	 * @return The identity matching the supplied requestURI
	 * @throws UnknownIdentityException if there is no identity with this id in the database
	 * @throws MalformedURLException if the requestURI isn't a valid FreenetURI
	 */
	public Identity getIdentityByURI(String uri) throws UnknownIdentityException, MalformedURLException {
		return getIdentityByURI(new FreenetURI(uri));
	}

	/**
	 * Gets an OwnIdentity by its requestURI (a {@link FreenetURI}).
	 * The OwnIdentity's unique identifier is extracted from the supplied requestURI.
	 * 
	 * @param uri The requestURI of the desired OwnIdentity
	 * @return The requested OwnIdentity
	 * @throws UnknownIdentityException if the OwnIdentity isn't in the database
	 */
	public OwnIdentity getOwnIdentityByURI(FreenetURI uri) throws UnknownIdentityException {
		return getOwnIdentityByID(IdentityID.constructAndValidateFromURI(uri).toString());
	}

	/**
	 * Gets an OwnIdentity by its requestURI (as String).
	 * The given String is converted to {@link FreenetURI} in order to extract a unique id.
	 * 
	 * @param uri The requestURI (as String) of the desired OwnIdentity
	 * @return The requested OwnIdentity
	 * @throws UnknownIdentityException if the OwnIdentity isn't in the database
	 * @throws MalformedURLException if the supplied requestURI is not a valid FreenetURI
	 */
	public OwnIdentity getOwnIdentityByURI(String uri) throws UnknownIdentityException, MalformedURLException {
		return getOwnIdentityByURI(new FreenetURI(uri));
	}
	
	/**
	 * Returns all identities that are in the database
	 * You have to synchronize on this WoT when calling the function and processing the returned list!
	 * 
	 * @return An {@link ObjectSet} containing all identities present in the database 
	 */
	@Override
	public ObjectSet<Identity> getAllIdentities() {
		final Query query = getDatabase().query();
		query.constrain(Identity.class);
		return new Persistent.InitializingObjectSet<Identity>(this, query);
	}
	
	public static enum SortOrder {
	    ByEditionAscending,
	    ByEditionDescending,
		ByNicknameAscending,
		ByNicknameDescending,
		ByScoreAscending,
		ByScoreDescending,
		ByLocalTrustAscending,
		ByLocalTrustDescending
	}

	/**
	 * Get a filtered and sorted list of identities.
	 * You have to synchronize on this WoT when calling the function and processing the returned list.
	 */
	public ObjectSet<Identity> getAllIdentitiesFilteredAndSorted(OwnIdentity truster, String nickFilter, SortOrder sortInstruction) {
		Query q = getDatabase().query();
		
		switch(sortInstruction) {
			case ByEditionAscending:
			case ByEditionDescending:
				q.constrain(Identity.class);
				// TODO: Performance: Add a member variable "mEdition" to Identity and let the
				// database sort by it instead of using SortedObjectSet below. Currently, class
				// Identity stores the edition inside the String which holds its FreenetURI. The
				// base URI is different for each identity so we cannot just sort upon the URI
				// string.
				// NOTICE: If implement this TODO, you will have to write database upgrade code to
				// populate the new member variable in old databases. This requires quite a bit of
				// work and good testing. Thus, I would suggest you implement it together with
				// all possible further sorting functions which also need new fields. You should
				// check the web interface's KnownIdentitiesPage for values which need sorting.
				// There is also a bugtracker entry for adding more sorting:
				// https://bugs.freenetproject.org/view.php?id=6501
				break;
			case ByNicknameAscending:
				q.constrain(Identity.class);
				q.descend("mNickname").orderAscending();
				break;
			case ByNicknameDescending:
				q.constrain(Identity.class);
				q.descend("mNickname").orderDescending();
				break;
			case ByScoreAscending:
				q.constrain(Score.class);
				q.descend("mTruster").constrain(truster).identity();
				q.descend("mValue").orderAscending();
				q = q.descend("mTrustee"); 
				break;
			case ByScoreDescending:
				// TODO: This excludes identities which have no score
				q.constrain(Score.class);
				q.descend("mTruster").constrain(truster).identity();
				q.descend("mValue").orderDescending();
				q = q.descend("mTrustee");
				break;
			case ByLocalTrustAscending:
				q.constrain(Trust.class);
				q.descend("mTruster").constrain(truster).identity();
				q.descend("mValue").orderAscending();
				q = q.descend("mTrustee");
				break;
			case ByLocalTrustDescending:
				// TODO: This excludes untrusted identities.
				q.constrain(Trust.class);
				q.descend("mTruster").constrain(truster).identity();
				q.descend("mValue").orderDescending();
				q = q.descend("mTrustee");
				break;
		}
		
		if(nickFilter != null) {
			nickFilter = nickFilter.trim();
			if(!nickFilter.equals("")) q.descend("mNickname").constrain(nickFilter).like();
		}
		
		final ObjectSet<Identity> result
			= new Persistent.InitializingObjectSet<Identity>(this, q);
		switch(sortInstruction) {
			case ByEditionAscending:
				return new SortedObjectSet<>(result, Identity::getLastFetchedEdition, false);
			case ByEditionDescending:
				return new SortedObjectSet<>(result, Identity::getLastFetchedEdition, true);
			default:
				return result;
		}
	}
	
	/**
	 * Returns all non-own identities that are in the database.
	 * 
	 * You have to synchronize on this WoT when calling the function and processing the returned list!
	 */
	public ObjectSet<Identity> getAllNonOwnIdentities() {
		final Query q = getDatabase().query();
		q.constrain(Identity.class);
		q.constrain(OwnIdentity.class).not();
		return new Persistent.InitializingObjectSet<Identity>(this, q);
	}
	
	/**
	 * Returns all non-own identities that are in the database, sorted descending by their date of modification, i.e. recently
	 * modified identities will be at the beginning of the list.
	 * 
	 * You have to synchronize on this WoT when calling the function and processing the returned list!
	 * 
	 * Used by the IntroductionClient for fetching puzzles from recently modified identities.
	 */
	public ObjectSet<Identity> getAllNonOwnIdentitiesSortedByModification () {
		final Query q = getDatabase().query();
		q.constrain(Identity.class);
		q.constrain(OwnIdentity.class).not();
		/* TODO: As soon as identities announce that they were online every day, uncomment the following line */
		/* q.descend("mLastChangedDate").constrain(new Date(CurrentTimeUTC.getInMillis() - 1 * 24 * 60 * 60 * 1000)).greater(); */
		q.descend("mLastFetchedDate").orderDescending();
		return new Persistent.InitializingObjectSet<Identity>(this, q);
	}
	
	/**
	 * Returns the identities of which an edition was downloaded after the given date, the most recent
	 * ones first. So the cost depends on how many are active, not on how many there are.
	 * 
	 * Includes own identities: Excluding them by a constraint would prevent the database from using
	 * the index of the date.
	 * 
	 * You have to synchronize on this WoT when calling the function and processing the returned list!
	 */
	public ObjectSet<Identity> getIdentitiesFetchedAfter(final Date date) {
		final Query q = getDatabase().query();
		q.constrain(Identity.class);
		q.descend("mLastFetchedDate").constrain(date).greater();
		q.descend("mLastFetchedDate").orderDescending();
		return new Persistent.InitializingObjectSet<Identity>(this, q);
	}
	
	/**
	 * Returns all own identities that are in the database
	 * You have to synchronize on this WoT when calling the function and processing the returned list!
	 * 
	 * @return An {@link ObjectSet} containing all identities present in the database.
	 */
	public ObjectSet<OwnIdentity> getAllOwnIdentities() {
		final Query q = getDatabase().query();
		q.constrain(OwnIdentity.class);
		return new Persistent.InitializingObjectSet<OwnIdentity>(this, q);
	}

	/**
	 * Gets the score of this identity in a trust tree.
	 * Each {@link OwnIdentity} has its own trust tree.
	 * 
	 * @param truster The owner of the trust tree
	 * @return The {@link Score} of this Identity in the required trust tree
	 * @throws NotInTrustTreeException if this identity is not in the required trust tree 
	 */
	public synchronized Score getScore(final OwnIdentity truster, final Identity trustee) throws NotInTrustTreeException {
		final Query query = getDatabase().query();
		query.constrain(Score.class);
		query.descend("mID").constrain(new ScoreID(truster, trustee).toString());
		final ObjectSet<Score> result = new Persistent.InitializingObjectSet<Score>(this, query);
		
		switch(result.size()) {
			case 1: 
				final Score score = result.next();
				assert(score.getTruster() == truster);
				assert(score.getTrustee() == trustee);
				return score;
			case 0: throw new NotInTrustTreeException(truster, trustee);
			default: throw new DuplicateScoreException(truster, trustee, result.size());
		}
	}

	/** @see #getScore(OwnIdentity, Identity) */
	public synchronized Score getScore(final String id) throws NotInTrustTreeException {
		// TODO: Code quality: assert(id is valid)
		
		final Query query = getDatabase().query();
		query.constrain(Score.class);
		query.descend("mID").constrain(id);
		final ObjectSet<Score> result = new Persistent.InitializingObjectSet<Score>(this, query);
		
		switch(result.size()) {
			case 1: return result.next();
			case 0: throw new NotInTrustTreeException(id);
			default: throw new DuplicateScoreException(id, result.size());
		}
	}

	/**
	 * Gets a list of all this Identity's Scores.
	 * You have to synchronize on this WoT around the call to this function and the processing of the returned list! 
	 * 
	 * @return An {@link ObjectSet} containing all {@link Score} this Identity has.
	 */
	public ObjectSet<Score> getScores(final Identity identity) {
		final Query query = getDatabase().query();
		query.constrain(Score.class);
		query.descend("mTrustee").constrain(identity).identity();
		return new Persistent.InitializingObjectSet<Score>(this, query);
	}
	
	/**
	 * Get a list of all scores which the passed own identity has assigned to other identities.
	 * 
	 * You have to synchronize on this WoT around the call to this function and the processing of the returned list! 
	 * @return An {@link ObjectSet} containing all {@link Score} this Identity has given.
	 */
	public ObjectSet<Score> getGivenScores(final OwnIdentity truster) {
		final Query query = getDatabase().query();
		query.constrain(Score.class);
		query.descend("mTruster").constrain(truster).identity();
		return new Persistent.InitializingObjectSet<Score>(this, query);
	}
	
	/**
	 * Gets the best score this Identity has in existing trust trees.
	 * 
	 * @return the best score this Identity has
	 * @throws NotInTrustTreeException If the identity has no score in any trusttree.
	 */
	public synchronized int getBestScore(final Identity identity) throws NotInTrustTreeException {
		int bestScore = Integer.MIN_VALUE;
		final ObjectSet<Score> scores = getScores(identity);
		
		if(scores.size() == 0)
			throw new NotInTrustTreeException(identity);
		
		// TODO: Cache the best score of an identity as a member variable.
		for(final Score score : scores) 
			bestScore = Math.max(score.getScore(), bestScore);
		
		return bestScore;
	}
	
	/**
	 * Gets the best capacity this identity has in any trust tree.
	 * @throws NotInTrustTreeException If the identity is not in any trust tree. Can be interpreted as capacity 0.
	 */
	public synchronized int getBestCapacity(final Identity identity) throws NotInTrustTreeException {
		int bestCapacity = 0;
		final ObjectSet<Score> scores = getScores(identity);
		
		if(scores.size() == 0)
			throw new NotInTrustTreeException(identity);
		
		// TODO: Cache the best score of an identity as a member variable.
		// TODO: Performance: Return early if bestCapacity == 100 because it cannot get any higher
		// than that. To ensure this doesn't break if the upper limit is changed add a MAX_CAPACITY
		// constant and use it in the array/enum which defines all capacities.
		for(final Score score : scores) 
			bestCapacity  = Math.max(score.getCapacity(), bestCapacity);
		
		return bestCapacity;
	}
	
	/**
	 * Get all scores in the database.
	 * You have to synchronize on this WoT when calling the function and processing the returned list!
	 */
	@Override
	public ObjectSet<Score> getAllScores() {
		final Query query = getDatabase().query();
		query.constrain(Score.class);
		return new Persistent.InitializingObjectSet<Score>(this, query);
	}
	
	/**
	 * Checks whether the given identity should be downloaded. 
	 * 
	 * Synchronization: You must synchronize on this WebOfTrust when using this function.
	 * 
	 * TODO: Performance: Various callers could be optimized by storing the value of this for all
	 * identities in a database table.
	 * 
	 * @return Returns true if the identity has any capacity > 0, any score >= 0 or if it is an own identity.
	 */
    public boolean shouldFetchIdentity(final Identity identity) {
		if(identity instanceof OwnIdentity) {
			// TODO: Performance: Get rid of the self-score check and just return true.
			// See main TODO at WoTTest.testSetTrust1().
			try {
				Score selfScore = getScore((OwnIdentity)identity, identity);
				assert(selfScore.getRank() == 0);
				assert(selfScore.getCapacity() == 100);
				assert(selfScore.getScore() == Integer.MAX_VALUE);
				return true;
			} catch(NotInTrustTreeException e) {
				// initTrustTreeWithoutCommit() not called yet
				return false;
			}
		}
		
		int bestScore = Integer.MIN_VALUE;
		int bestCapacity = 0;
		final ObjectSet<Score> scores = getScores(identity);
			
		if(scores.size() == 0)
			return false;
			
		// TODO: Cache the best score of an identity as a member variable.
		for(Score score : scores) { 
			bestCapacity  = Math.max(score.getCapacity(), bestCapacity);
			bestScore  = Math.max(score.getScore(), bestScore);
			
			// Notice: Identitys with negative score are considered as distrusted, so one might
			// wonder why we hereby download identities even if their Score is negative just because
			// their capacity is > 0.
			// This is to ensure that the fetching algorithm allows the score computation algorithm
			// to be "stable": It should yield the same resulting scores independent of the order in
			// which identities are downloaded.
			// If an identity has a capacity of > 0, it is eligible to vote, and thus might cause
			// the negative score it has to disappear if we do still download its trust lists
			// *after* the Score is already negative (= changed order of downloading).
			// This isn't self-voting, it is rather caused by the fact that downloading its votes
			// could cause many identities to appear which have a much higher capacity than the
			// current distrusters. Those new identities will cause the current distrusters to be
			// distrusted; and thus make the currently negative score positive. In other words the
			// rank graph could be structured completely differently, where the current distrusted
			// identity has a much lower rank than the current distrusters, and thus its trustees
			// have higher voting powers than the current distrusters.
			// See the unit tests with "Stability" in their names in class WoTTest for examples of
			// orders of download which are susceptible to instability if we don't do our job
			// properly.
			if(bestCapacity > 0 || bestScore >= 0)
				return true;
		}
			
		return false;
	}

	/**
	 * Same as {@link #shouldFetchIdentity(Identity)} except for pretending that only the given
	 * {@link Score} exists.
	 * I.e. tells you whether the {@link Identity} should be fetched from the perspective of the
	 * {@link OwnIdentity} who gave the passed Score, ignoring all other OwnIdentitys decision.
	 * The return value of this is wrong if the given Score does not indicate that the Identity
	 * should be fetched, but there are other Scores which do: If only a single OwnIdentity wants
	 * an Identity to be fetched, we must fetch it.
	 * In other words: {@link #shouldFetchIdentity(Identity)} is equals to the logical OR between
	 * the return values of this function here being called for all scores in the database.
	 * 
	 * Can be used to decide whether changing of a single Score might change the return value of
	 * the global {@link #shouldFetchIdentity(Identity)}.
	 */
	public boolean shouldMaybeFetchIdentity(final Score score) {
		Identity identity = score.getTrustee();
		if(identity instanceof OwnIdentity) {
			// TODO: Performance: Get rid of the self-score check and just return true.
			// See main TODO at WoTTest.testSetTrust1().
			// FIXME: Actually it not only seems to be a performance reason but also possibly a bug
			// that we query the Score from the database. This function should only decide the
			// passed Score, not from something else queried from the database!? Investigate why I
			// wrote the function this way and if it is not necessary then remove this check.
			try {
				// Don't use getScore(OwnIdentity, Identity) because the callers pass clone()s to us
				Score selfScore = getScore(new ScoreID(identity, identity).toString());
				assert(selfScore.getRank() == 0);
				assert(selfScore.getCapacity() == 100);
				assert(selfScore.getScore() == Integer.MAX_VALUE);
				return true;
			} catch(NotInTrustTreeException e) {
				// initTrustTreeWithoutCommit() not called yet
				return false;
			}
		}
		
		return score.getCapacity() > 0 || score.getScore() >= 0;
	}

	/**
	 * Gets non-own Identities matching a specified score criteria.
	 * TODO: Rename to getNonOwnIdentitiesByScore. Or even better: Make it return own identities as well, this will speed up the database query and clients might be ok with it.
	 * You have to synchronize on this WoT when calling the function and processing the returned list!
	 * 
	 * @param truster The owner of the trust tree, null if you want the trusted identities of all owners.
	 * @param select Score criteria, can be > zero, zero or negative. Greater than zero returns all identities with score >= 0, zero with score equal to 0
	 * 		and negative with score < 0. Zero is included in the positive range by convention because solving an introduction puzzle gives you a trust value of 0.
	 * @return an {@link ObjectSet} containing Scores of the identities that match the criteria
	 */
	public ObjectSet<Score> getIdentitiesByScore(final OwnIdentity truster, final int select) {
		final Query query = getDatabase().query();
		query.constrain(Score.class);
		if(truster != null)
			query.descend("mTruster").constrain(truster).identity();
		query.descend("mTrustee").constrain(OwnIdentity.class).not();
	
		/* We include 0 in the list of identities with positive score because solving captchas gives no points to score */
		
		if(select > 0)
			query.descend("mValue").constrain(0).smaller().not();
		else if(select < 0)
			query.descend("mValue").constrain(0).smaller();
		else 
			query.descend("mValue").constrain(0);

		return  new Persistent.InitializingObjectSet<Score>(this, query);
	}
	
	/**
	 * Gets {@link Trust} from a specified truster to a specified trustee.
	 * 
	 * @param truster The identity that gives trust to this Identity
	 * @param trustee The identity which receives the trust
	 * @return The trust given to the trustee by the specified truster
	 * @throws NotTrustedException if the truster doesn't trust the trustee
	 */
	public Trust getTrust(final Identity truster, final Identity trustee) throws NotTrustedException, DuplicateTrustException {
		return getTrust(new TrustID(truster, trustee).toString());
	}

    /**
     * @see #getTrust(Identity, Identity)
     * @param trusterID A valid {@link IdentityID}.
     * @param trusteeID A valid {@link IdentityID}. 
     */
    public Trust getTrust(final String trusterID, final String trusteeID)
            throws DuplicateTrustException, NotTrustedException {
        
        return getTrust(new TrustID(trusterID, trusteeID).toString());
    }

	/**
	 * Gets the {@link Trust} with the given {@link TrustID}. 
	 * 
	 * @see #getTrust(Identity, Identity)
	 */
	public synchronized Trust getTrust(final String trustID) throws NotTrustedException, DuplicateTrustException {
		final Query query = getDatabase().query();
		query.constrain(Trust.class);
		query.descend("mID").constrain(trustID);
		final ObjectSet<Trust> result = new Persistent.InitializingObjectSet<Trust>(this, query);
		
		switch(result.size()) {
			case 1: 
				final Trust trust = result.next();
				assert(trustID.equals(new TrustID(trust.getTruster(), trust.getTrustee()).toString()));
				return trust;
			case 0: throw new NotTrustedException(trustID);
			default: throw new DuplicateTrustException(trustID, result.size());
		}
	}

	/**
	 * Gets all trusts given by the given truster.
	 * You have to synchronize on this WoT when calling the function and processing the returned list!
	 * 
	 * @return An {@link ObjectSet} containing all {@link Trust} the passed Identity has given.
	 */
	public ObjectSet<Trust> getGivenTrusts(final Identity truster) {
		final Query query = getDatabase().query();
		query.constrain(Trust.class);
		query.descend("mTruster").constrain(truster).identity();
		return new Persistent.InitializingObjectSet<Trust>(this, query);
	}
	
	/**
	 * Gets all trusts given by the given truster.
	 * The result is sorted descending by the time we last fetched the trusted identity. 
	 * You have to synchronize on this WoT when calling the function and processing the returned list!
	 * 
	 * @return An {@link ObjectSet} containing all {@link Trust} the passed Identity has given.
	 */
	public ObjectSet<Trust> getGivenTrustsSortedDescendingByLastSeen(final Identity truster) {
		final Query query = getDatabase().query();
		query.constrain(Trust.class);
		query.descend("mTruster").constrain(truster).identity();
		query.descend("mTrustee").descend("mLastFetchedDate").orderDescending();
		
		return new Persistent.InitializingObjectSet<Trust>(this, query);
	}
	
	/**
	 * Gets given trust values of an identity matching a specified trust value criteria.
	 * You have to synchronize on this WoT when calling the function and processing the returned list!
	 * 
	 * TODO: Performance: Review all uses of {@link #getGivenTrusts(Identity)}, which doesn't
	 * provide a filter for >= 0 / < 0 Trusts, for whether they can be done by this function
	 * instead. It's faster to let the database do filtering before returning the query results.
	 * 
	 * @param truster The identity which given the trust values.
	 * @param select Trust value criteria, can be > zero, zero or negative. Greater than zero returns all trust values >= 0, zero returns trust values equal to 0.
	 * 		Negative returns trust values < 0. Zero is included in the positive range by convention because solving an introduction puzzle gives you a value of 0.
	 * @return an {@link ObjectSet} containing received trust values that match the criteria.
	 */
	public ObjectSet<Trust> getGivenTrusts(final Identity truster, final int select) {
		final Query query = getDatabase().query();
		query.constrain(Trust.class);
		query.descend("mTruster").constrain(truster).identity();
	
		/* We include 0 in the list of identities with positive trust because solving captchas gives 0 trust */
		
		if(select > 0)
			query.descend("mValue").constrain(0).smaller().not();
		else if(select < 0 )
			query.descend("mValue").constrain(0).smaller();
		else 
			query.descend("mValue").constrain(0);

		return new Persistent.InitializingObjectSet<Trust>(this, query);
	}
	/**
	 * Gets all trusts given by the given truster in a trust list with a different edition than the passed in one.
	 * You have to synchronize on this WoT when calling the function and processing the returned list!
	 */
	protected ObjectSet<Trust> getGivenTrustsOfDifferentEdition(final Identity truster, final long edition) {
		final Query q = getDatabase().query();
		q.constrain(Trust.class);
		q.descend("mTruster").constrain(truster).identity();
		q.descend("mTrusterTrustListEdition").constrain(edition).not();
		return new Persistent.InitializingObjectSet<Trust>(this, q);
	}

	/**
	 * Gets all trusts received by the given trustee.
	 * You have to synchronize on this WoT when calling the function and processing the returned list!
	 * 
	 * @return An {@link ObjectSet} containing all {@link Trust} the passed Identity has received.
	 */
	public ObjectSet<Trust> getReceivedTrusts(final Identity trustee) {
		final Query query = getDatabase().query();
		query.constrain(Trust.class);
		query.descend("mTrustee").constrain(trustee).identity();
		return new Persistent.InitializingObjectSet<Trust>(this, query);
	}
	
	/**
	 * Gets received trust values of an identity matching a specified trust value criteria.
	 * You have to synchronize on this WoT when calling the function and processing the returned list!
	 * 
	 * @param trustee The identity which has received the trust values.
	 * @param select Trust value criteria, can be > zero, zero or negative. Greater than zero returns all trust values >= 0, zero returns trust values equal to 0.
	 * 		Negative returns trust values < 0. Zero is included in the positive range by convention because solving an introduction puzzle gives you a value of 0.
	 * @return an {@link ObjectSet} containing received trust values that match the criteria.
	 */
	public ObjectSet<Trust> getReceivedTrusts(final Identity trustee, final int select) {		
		final Query query = getDatabase().query();
		query.constrain(Trust.class);
		query.descend("mTrustee").constrain(trustee).identity();
	
		/* We include 0 in the list of identities with positive trust because solving captchas gives 0 trust */
		
		if(select > 0)
			query.descend("mValue").constrain(0).smaller().not();
		else if(select < 0 )
			query.descend("mValue").constrain(0).smaller();
		else 
			query.descend("mValue").constrain(0);

		return new Persistent.InitializingObjectSet<Trust>(this, query);
	}
	
	/**
	 * Gets all trusts.
	 * You have to synchronize on this WoT when calling the function and processing the returned list!
	 * 
	 * @return An {@link ObjectSet} containing all {@link Trust} the passed Identity has received.
	 */
	@Override
	public ObjectSet<Trust> getAllTrusts() {
		final Query query = getDatabase().query();
		query.constrain(Trust.class);
		return new Persistent.InitializingObjectSet<Trust>(this, query); 
	}

	public synchronized String getProperty(String identityID, String property) throws InvalidParameterException, UnknownIdentityException {
		return getIdentityByID(identityID).getProperty(property);
	}

	/**
	 * Gets the amount of non-own identities which were never fetched yet but will be fetched.<br>
	 * This is identities for which {@link #shouldFetchIdentity(Identity)} returns true but
	 * {@link Identity#getLastFetchedDate()} is <code>new Date(0)</code>.<br><br>
	 * 
	 * Notice: This is an expensive database query and thus should only be used for manual
	 * statistical inquiries at the UI; do not use it in program logic. */
	public int getNumberOfUnfetchedIdentities() {
		Query query = getDatabase().query();
		query.constrain(Identity.class);
		query.constrain(OwnIdentity.class).not();
		query.descend("mLastFetchedDate").constrain(new Date(0));
		
		// TODO: Performance: Once we have a database table for the value of shouldFetchIdentity()
		// for each identity remove this loop and do everything in the database query.
		int count = 0;
		for(Identity identity : new Persistent.InitializingObjectSet<Identity>(this, query)) {
			if(shouldFetchIdentity(identity))
				++count;
		}
		return count;
	}

}
