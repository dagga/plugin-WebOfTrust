/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database;

/** A constraint of a {@link Query}. Without calling any of the functions: The field equals the value. */
public interface Constraint {

	/** The field refers to the given object itself, which must be stored, or is null if the given object is null. */
	Constraint identity();

	/** The value of the field is greater than the given one. False if the field is null. */
	Constraint greater();

	/** The value of the field is smaller than the given one. False if the field is null. */
	Constraint smaller();

	/** Inverts the constraint: greater().not() means smaller or equal, or null. For smaller().not() it is undefined whether null matches. */
	Constraint not();

	/** The String field contains the given String, ignoring case. False if the field is null. */
	Constraint like();

	/** Matches if this constraint or the given one matches. Both must belong to the same query. */
	Constraint or(Constraint other);

}
