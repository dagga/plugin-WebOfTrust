/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

/** An access to the database failed, for example because the disk is full. */
public final class DatabaseException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	DatabaseException(Exception cause) {
		super(cause);
	}

	DatabaseException(String message) {
		super(message);
	}

	DatabaseException(String message, Throwable cause) {
		super(message, cause);
	}

}
