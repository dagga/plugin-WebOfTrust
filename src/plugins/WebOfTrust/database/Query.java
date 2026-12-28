/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database;

/**
 * A query of the objects in a {@link Database}. All constraints must match. Example:<br>
 * <code>
 * final Query query = db.query();<br>
 * query.constrain(Message.class); // Also returns the subclasses<br>
 * query.constrain(OwnMessage.class).not();<br>
 * query.descend("mAuthor").constrain(author).identity();<br>
 * query.descend("mDate").orderDescending();<br>
 * ObjectSet&lt;Message&gt; result = query.execute();
 * </code>
 */
public interface Query {

	/**
	 * Without {@link #descend(String)}: Only return objects of the class or interface, including its subclasses. The constraint can be
	 * inverted with {@link Constraint#not()}. The first constraint of each query must be a class.<br>
	 * After {@link #descend(String)}: Only return objects whose field has the given value. If the value is a persistent object use
	 * {@link Constraint#identity()}, also if it is null.
	 */
	Constraint constrain(Object classOrValue);

	/** @return A query for the field with the given name, of the class of this query or of the class to which its field refers. */
	Query descend(String fieldName);

	/**
	 * Sorts by the field on which this is called. Strings are sorted as by {@link String#compareTo(String)} if they are ASCII. The order of
	 * other Strings, of equal values and of null is undefined.
	 */
	Query orderAscending();

	/** The reverse of {@link #orderAscending()}. */
	Query orderDescending();

	<Type> ObjectSet<Type> execute();

}
