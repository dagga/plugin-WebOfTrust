/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.dbfixture;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;

import com.db4o.Db4o;
import com.db4o.ObjectContainer;
import com.db4o.ext.ExtObjectContainer;
import com.db4o.ext.StoredClass;

import plugins.WebOfTrust.Configuration;
import plugins.WebOfTrust.Db4oDatabase;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.database.Database;
import plugins.WebOfTrust.database.ObjectSet;
import plugins.WebOfTrust.database.Query;
import plugins.WebOfTrust.introduction.IntroductionPuzzle;
import plugins.WebOfTrust.introduction.OwnIntroductionPuzzle;
import plugins.WebOfTrust.tnr.CanonicalDump;

/**
 * Complements {@link CanonicalDump} for the database upgrade non-regression tests: Dumps the
 * {@link IntroductionPuzzle}s and the {@link Configuration} entries of a {@link WebOfTrust}, and
 * the number of stored objects per class of a raw db4o database file.
 *
 * Like CanonicalDump the output is sorted and does not contain random values or the current date:
 * The UUID part of the IDs of {@link OwnIntroductionPuzzle}s is random and replaced by "&lt;uuid&gt;",
 * their dates are derived from the date of creation and not dumped. */
public final class DatabaseContentDump {

	private DatabaseContentDump() {}

	/** {@link CanonicalDump#dump(WebOfTrust)} plus {@link #dumpPuzzles(WebOfTrust)} plus
	 *  {@link #dumpConfiguration(WebOfTrust)}. */
	public static String dumpAll(WebOfTrust wot) {
		return new CanonicalDump().dump(wot) + dumpPuzzles(wot) + dumpConfiguration(wot);
	}

	public static String dumpPuzzles(WebOfTrust wot) {
		List<String> lines = new ArrayList<String>();
		synchronized(wot) {
		synchronized(wot.getIntroductionPuzzleStore()) {
			Query q = wot.getDatabase().query();
			q.constrain(IntroductionPuzzle.class);
			ObjectSet<IntroductionPuzzle> puzzles = q.execute();
			for(IntroductionPuzzle p : puzzles) {
				p.initializeTransient(wot);
				lines.add(dumpPuzzle(p));
			}
		}
		}
		return section("IntroductionPuzzles", lines);
	}

	private static String dumpPuzzle(IntroductionPuzzle p) {
		boolean own = p instanceof OwnIntroductionPuzzle;
		String inserterID = p.getInserter().getID();
		String id = p.getID();
		String uuid = id.substring(0, id.indexOf('@'));
		if(own)
			id = id.replace(uuid, "<uuid>");

		StringBuilder s = new StringBuilder();
		s.append(id);
		s.append(" type=").append(own ? "OwnIntroductionPuzzle" : "IntroductionPuzzle");
		s.append(" inserter=").append(inserterID);
		s.append(" puzzleType=").append(p.getType());
		s.append(" mimeType=").append(p.getMimeType());
		s.append(" data=").append(Arrays.toString(p.getData()));
		s.append(" index=").append(p.getIndex());
		s.append(" solved=").append(p.wasSolved());
		s.append(" inserted=").append(p.wasInserted());
		String solver = "null";
		if(p.wasSolved() && p.getSolver() != null)
			solver = p.getSolver().getID();
		s.append(" solver=").append(solver);
		String solutionURI;
		try {
			solutionURI = p.getSolutionURI().toString();
			if(own)
				solutionURI = solutionURI.replace(uuid, "<uuid>");
		} catch(IllegalStateException e) {
			solutionURI = "null";
		}
		s.append(" solutionURI=").append(solutionURI);
		if(!own) {
			s.append(" requestURI=").append(p.getRequestURI());
			s.append(" dateOfInsertion=").append(date(p.getDateOfInsertion()));
			s.append(" validUntil=").append(date(p.getValidUntilDate()));
		}
		return s.toString();
	}

	public static String dumpConfiguration(WebOfTrust wot) {
		List<String> lines = new ArrayList<String>();
		synchronized(wot) {
			Configuration c = wot.getConfig();
			for(String key : c.getAllStringKeys())
				lines.add("string " + key + "=" + c.getString(key));
			for(String key : c.getAllIntKeys())
				lines.add("int " + key + "=" + c.getInt(key));
		}
		return section("Configuration", lines);
	}

	/**
	 * Opens the given db4o database file read-only, without the configuration of WoT, and dumps the
	 * names of the stored classes with the number of their instances. Does not need the classes to
	 * exist, so it shows the raw content of a database of another WoT version.
	 * ATTENTION: Pass a copy of a fixture, not the fixture itself. */
	@SuppressWarnings("deprecation")
	public static String dumpStoredClasses(File databaseFile) {
		com.db4o.config.Configuration config = Db4o.newConfiguration();
		config.readOnly(true);
		ObjectContainer db = Db4o.openFile(config, databaseFile.getAbsolutePath());
		try {
			return dumpStoredClasses(db.ext());
		} finally {
			db.close();
		}
	}

	public static String dumpStoredClasses(ExtObjectContainer db) {
		List<String> lines = new ArrayList<String>();
		for(StoredClass c : db.storedClasses())
			lines.add(c.getName() + " instances=" + c.getIDs().length);
		return section("StoredClasses", lines);
	}

	/** @return The number of stored instances of the class with the given name, 0 if the database
	 *      does not know the class. Works without loading the class. */
	public static int countStoredInstances(Database db, String className) {
		StoredClass c = ((Db4oDatabase)db).getContainer().storedClass(className);
		return c == null ? 0 : c.getIDs().length;
	}

	/** Copies the given file into the given directory, keeping its name. */
	public static File copy(File source, File targetDirectory) throws IOException {
		File target = new File(targetDirectory, source.getName());
		InputStream in = new FileInputStream(source);
		try {
			OutputStream out = new FileOutputStream(target);
			try {
				byte[] buffer = new byte[64 * 1024];
				int read;
				while((read = in.read(buffer)) > 0)
					out.write(buffer, 0, read);
			} finally {
				out.close();
			}
		} finally {
			in.close();
		}
		return target;
	}

	private static String section(String title, List<String> lines) {
		Collections.sort(lines);
		StringBuilder out = new StringBuilder();
		out.append("# ").append(title).append(" (").append(lines.size()).append(")\n");
		for(String line : lines)
			out.append(line).append('\n');
		return out.toString();
	}

	private static String date(Date d) {
		if(d == null)
			return "null";
		SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'");
		f.setTimeZone(TimeZone.getTimeZone("UTC"));
		return f.format(d);
	}

}
