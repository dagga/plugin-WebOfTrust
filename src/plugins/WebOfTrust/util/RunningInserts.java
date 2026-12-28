/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.util;

import java.util.Date;
import java.util.HashMap;
import java.util.Map;

/**
 * Remembers for each OwnIdentity which edition the IdentityInserter exported last, and what the
 * date of the last change of the OwnIdentity was then.
 * 
 * An insert can take many minutes, and the user can change the OwnIdentity meanwhile. The inserted
 * edition doesn't contain such a change. This class allows to notice that:
 * - when fred reports the success of the insert. The change must then cause another insert.
 * - when the IdentityDownloader has downloaded our own edition before fred reports the success.
 *   Importing it would undo the change.
 * 
 * An edition is remembered even if its insert was aborted or failed: It may have reached the
 * network nevertheless. If the same edition is exported again then the first export stays
 * remembered, as we don't know which one is on the network.
 * 
 * Only kept in memory. All functions must be called while synchronized on the WebOfTrust. */
public final class RunningInserts {

	private static final class Export {
		final long mEdition;
		final Date mExportDate;
		Date mLastChangeDate;

		Export(long edition, Date exportDate, Date lastChangeDate) {
			mEdition = edition;
			mExportDate = (Date)exportDate.clone();
			mLastChangeDate = (Date)lastChangeDate.clone();
		}
	}

	private final Map<String, Export> mExports = new HashMap<>();

	/** Must be called when the given edition of an OwnIdentity was exported for being inserted. */
	public void onExported(String ownIdentityID, long edition, Date lastChangeDate) {
		Export previous = mExports.get(ownIdentityID);
		if(previous == null || previous.mEdition != edition) {
			mExports.put(ownIdentityID,
				new Export(edition, CurrentTimeUTC.get(), lastChangeDate));
		}
	}

	/** Must be called after the given edition was downloaded and imported.
	 *  @param lastChangeDate The date after the import. It is no change made by the user. */
	public void onImported(String ownIdentityID, long edition, Date lastChangeDate) {
		Export export = mExports.get(ownIdentityID);
		if(export != null && export.mEdition == edition)
			export.mLastChangeDate = (Date)lastChangeDate.clone();
	}

	/** Must be called when the OwnIdentity was deleted, or once it doesn't matter anymore which
	 *  edition was exported because its insert has succeeded. */
	public void forget(String ownIdentityID) {
		mExports.remove(ownIdentityID);
	}

	/** @return The date of the export of the given edition if the OwnIdentity was changed since
	 *     then. Null if it wasn't changed, or if we didn't export that edition. */
	public Date getExportDateIfChangedSince(String ownIdentityID, long edition,
			Date lastChangeDate) {
		
		Export export = mExports.get(ownIdentityID);
		return export != null && export.mEdition == edition
			&& lastChangeDate.after(export.mLastChangeDate)
				? (Date)export.mExportDate.clone() : null;
	}
}
