/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static org.junit.Assert.assertEquals;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import plugins.WebOfTrust.database.Query;

import freenet.keys.FreenetURI;
import plugins.WebOfTrust.Identity.FetchState;
import plugins.WebOfTrust.network.input.EditionHint;
import plugins.WebOfTrust.tnr.Keys;

/**
 * Tests of {@link XMLTransformer#importIntroduction(OwnIdentity, java.io.InputStream)}, i.e. of
 * the import of the solution of an introduction puzzle, as far as the IdentityFetcher rewrite
 * changed it: the edition in the solution is stored as an {@link EditionHint} of the puzzle
 * owner. */
public final class XMLTransformerIntroductionImportTest extends AbstractJUnit4BaseTest {

	private WebOfTrust mWoT;

	private OwnIdentity mOwner;

	@Before public void setUp() throws Exception {
		mWoT = constructEmptyWebOfTrust();
		// Publishing the trust list adds the context which allows introduction.
		mOwner = mWoT.createOwnIdentity(new FreenetURI(Keys.INSERT_O), "Owner", true, "Test");
	}

	@Override protected WebOfTrust getWebOfTrust() {
		return mWoT;
	}

	private Identity importIntroduction(String requestURI, long edition) throws Exception {
		String uri = new FreenetURI(requestURI).setSuggestedEdition(edition).toString();
		String xml = "<?xml version=\"1.1\" encoding=\"UTF-8\" standalone=\"no\"?>\n"
			+ "<WebOfTrust Version=\"1\">\n<IdentityIntroduction Version=\"1\">\n"
			+ "<Identity URI=\"" + uri + "\"/>\n"
			+ "</IdentityIntroduction>\n</WebOfTrust>\n";
		synchronized(mWoT) {
			return mWoT.getXMLTransformer().importIntroduction(
				mWoT.getOwnIdentityByID(mOwner.getID()),
				new ByteArrayInputStream(xml.getBytes("UTF-8")));
		}
	}

	/** An unknown solver is created, receives a trust of 0 and its edition becomes an
	 *  EditionHint of the puzzle owner. */
	@Test public void testUnknownSolver() throws Exception {
		Identity solver = importIntroduction(Keys.REQUEST_A, 4);

		solver = mWoT.getIdentityByID(solver.getID());
		assertEquals(FetchState.NotFetched, solver.getCurrentEditionFetchState());
		assertEquals(-1, solver.getLastFetchedEdition());
		assertEquals(0, mWoT.getTrust(mOwner, solver).getValue());
		assertEquals(asList(solver.getID() + "@4"), getEditionHintsOfOwner());
	}

	/** The solution of a puzzle may contain the edition -1, e.g. if the solver did not insert
	 *  its identity yet: The introduction must be accepted without an EditionHint. */
	@Test public void testEditionMinusOne() throws Exception {
		Identity solver = importIntroduction(Keys.REQUEST_A, -1);

		solver = mWoT.getIdentityByID(solver.getID());
		assertEquals(0, mWoT.getTrust(mOwner, solver).getValue());
		assertEquals(0, solver.getLatestEditionHint());
		assertEquals(emptyList(), getEditionHintsOfOwner());
	}

	/** A known solver keeps its fetch state, the edition of the solution becomes an EditionHint
	 *  if it is newer than the last fetched edition. Importing the solution again does not
	 *  change anything. */
	@Test public void testKnownSolver() throws Exception {
		Identity solver = mWoT.addIdentity(Keys.REQUEST_A);

		importIntroduction(Keys.REQUEST_A, 7);
		importIntroduction(Keys.REQUEST_A, 7);

		solver = mWoT.getIdentityByID(solver.getID());
		assertEquals(FetchState.NotFetched, solver.getCurrentEditionFetchState());
		assertEquals(0, mWoT.getTrust(mOwner, solver).getValue());
		assertEquals(asList(solver.getID() + "@7"), getEditionHintsOfOwner());
	}

	/** @return "targetID@edition" of every {@link EditionHint} provided by the puzzle owner,
	 *  except the one which the IdentityDownloaderSlow creates for the owner itself. */
	private List<String> getEditionHintsOfOwner() {
		ArrayList<String> result = new ArrayList<>();
		synchronized(mWoT) {
			Query q = mWoT.getDatabase().query();
			q.constrain(EditionHint.class);
			for(Object o : q.execute()) {
				EditionHint h = (EditionHint)o;
				h.initializeTransient(mWoT);
				String source = h.getSourceIdentity().getID();
				String target = h.getTargetIdentity().getID();
				if(source.equals(mOwner.getID()) && !target.equals(mOwner.getID()))
					result.add(target + "@" + h.getEdition());
			}
		}
		Collections.sort(result);
		return result;
	}

}
