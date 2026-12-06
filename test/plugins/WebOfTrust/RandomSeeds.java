/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust;

import java.util.Random;

/**
 * Provides the seeds of the pseudo random number generators of the unit tests.
 *
 * By default every test uses a new random seed, which it prints to stdout. To reproduce a failed
 * run pass the printed seed as system property "wot.test.seed", with Gradle:
 *
 *     ./gradlew test -Ptest.class=SomeTest -Ptest.seed=1234
 *
 * (Not named "*Test*" because the build would then consider it a test class.) */
public final class RandomSeeds {

	public static final String SEED_PROPERTY = "wot.test.seed";

	private RandomSeeds() {}

	/** @return The value of the system property {@link #SEED_PROPERTY} if it is set, otherwise a
	 *     new random seed. */
	public static long next() {
		String override = System.getProperty(SEED_PROPERTY);
		if(override != null && !override.trim().isEmpty())
			return Long.parseLong(override.trim());

		return new Random().nextLong();
	}

}
