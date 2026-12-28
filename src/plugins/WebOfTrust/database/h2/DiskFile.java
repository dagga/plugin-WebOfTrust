/* This code is part of Freenet. It is distributed under the GNU General
 * Public License, version 2 (or at your option any later version). See
 * http://www.gnu.org/ for further details of the GPL. */
package plugins.WebOfTrust.database.h2;

import java.io.IOException;
import java.io.RandomAccessFile;

/** The file of {@link SafeFilePath}. Only separate so tests can record what is written to the disk. */
class DiskFile extends RandomAccessFile {

	DiskFile(String path, String mode) throws IOException {
		super(path, mode);
	}

	/** Returns when the disk has everything which was written. */
	void sync() throws IOException {
		getFD().sync();
	}

}
