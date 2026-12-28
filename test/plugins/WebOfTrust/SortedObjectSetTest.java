/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import static java.util.Arrays.asList;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

import org.junit.Test;

import plugins.WebOfTrust.database.ObjectSet;

/** The order of equal elements is tested by {@link IdentitySortOrderTest}. */
public final class SortedObjectSetTest {

	private static SortedObjectSet<Long> sort(boolean descending, Long... values) {
		return new SortedObjectSet<Long>(
			new ListObjectSet(asList(values)), Long::longValue, descending);
	}

	@Test public void testSort() {
		assertEquals(asList(-1L, 2L, 5L, Long.MAX_VALUE),
			sort(false, 5L, -1L, Long.MAX_VALUE, 2L).toList());
		assertEquals(asList(Long.MAX_VALUE, 5L, 2L, -1L),
			sort(true, 5L, -1L, Long.MAX_VALUE, 2L).toList());
	}

	@Test public void testAllPermutations() {
		assertAllPermutationsAreSorted(new ArrayList<Long>(), asList(1L, 2L, 2L, 3L, 4L, 4L));
	}

	private void assertAllPermutationsAreSorted(List<Long> chosen, List<Long> remaining) {
		if(remaining.isEmpty()) {
			List<Long> expected = new ArrayList<Long>(chosen);
			Collections.sort(expected);
			Long[] values = chosen.toArray(new Long[0]);
			assertEquals(expected, sort(false, values).toList());
			Collections.reverse(expected);
			assertEquals(expected, sort(true, values).toList());
			return;
		}

		for(int i = 0; i < remaining.size(); ++i) {
			List<Long> nextChosen = new ArrayList<Long>(chosen);
			List<Long> nextRemaining = new ArrayList<Long>(remaining);
			nextChosen.add(nextRemaining.remove(i));
			assertAllPermutationsAreSorted(nextChosen, nextRemaining);
		}
	}

	@Test public void testAccess() {
		SortedObjectSet<Long> set = sort(false, 3L, 1L, 2L);
		assertEquals(3, set.size());
		assertFalse(set.isEmpty());
		assertEquals(Long.valueOf(1), set.get(0));
		assertEquals(Long.valueOf(3), set.get(2));

		// Independent of the iterators and of get()
		assertTrue(set.hasNext());
		assertEquals(Long.valueOf(1), set.next());
		assertEquals(asList(1L, 2L, 3L), set.toList());
		assertEquals(Long.valueOf(2), set.next());
		assertEquals(Long.valueOf(3), set.next());
		assertFalse(set.hasNext());
	}

	@Test public void testEmpty() {
		SortedObjectSet<Long> set = sort(true);
		assertEquals(0, set.size());
		assertTrue(set.isEmpty());
		assertFalse(set.hasNext());
		assertFalse(set.iterator().hasNext());
	}


	private static final class ListObjectSet implements ObjectSet<Long> {
		private final List<Long> mList;

		ListObjectSet(List<Long> list) {
			mList = list;
		}

		@Override public boolean hasNext() {
			throw new UnsupportedOperationException("Not used");
		}

		@Override public Long next() {
			throw new UnsupportedOperationException("Not used");
		}

		@Override public Long get(int index) {
			return mList.get(index);
		}

		@Override public int size() {
			return mList.size();
		}

		@Override public boolean isEmpty() {
			return mList.isEmpty();
		}

		@Override public Iterator<Long> iterator() {
			return mList.iterator();
		}
	}

}
