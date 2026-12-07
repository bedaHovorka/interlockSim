/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482, fix round 1): the build and platform the replay header pins, on the JVM.
 */
package cz.vutbr.fit.interlockSim.util

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.startsWith
import org.junit.jupiter.api.Test

/**
 * On the JVM the replay header's build comes from the manifest of the jar the classes were loaded from; the test run
 * loads them from the build tree, which has none, so it is the development build. The platform names the JVM, the
 * operating system and the architecture.
 */
class BuildIdentityJvmTest {
	@Test
	fun `classes loaded from the build tree are the development build`() {
		assertThat(BuildIdentity.build).isEqualTo(DEVELOPMENT_BUILD)
	}

	@Test
	fun `the platform names the JVM with its operating system and architecture`() {
		val expected =
			"jvm/" + System.getProperty("os.name").lowercase().replace(' ', '_') + "/" +
				System.getProperty("os.arch").lowercase()

		assertThat(BuildIdentity.platform).startsWith("jvm/")
		assertThat(BuildIdentity.platform).isEqualTo(expected)
	}

	@Test
	fun `the build of a manifest joins its version and its commit`() {
		assertThat(BuildIdentity.buildOf("1.0", "54fcbc3e")).isEqualTo("1.0+54fcbc3e")
		assertThat(BuildIdentity.buildOf("1.0", "54fcbc3e+dirty")).isEqualTo("1.0+54fcbc3e+dirty")
		assertThat(BuildIdentity.buildOf("1.0", null)).isEqualTo("1.0+?")
		assertThat(BuildIdentity.buildOf(null, null)).isNull()
	}
}
