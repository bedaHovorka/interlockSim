/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482): the replay header's kDisco version follows gradle.properties.
 */
package cz.vutbr.fit.interlockSim.command.replay

import assertk.assertThat
import assertk.assertions.isEqualTo
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Properties

/**
 * Tripwire (Issue #1482): [KDISCO_VERSION], which the replay header records and checks, is the `kdiscoVersion` of
 * the repository's `gradle.properties`, the version the build resolves. A kDisco bump must update both.
 */
class KdiscoVersionTripwireTest {
	@Test
	fun `the replay header's kDisco version is the build's`() {
		val properties = Properties()
		File("../gradle.properties").inputStream().use { properties.load(it) }

		assertThat(KDISCO_VERSION).isEqualTo(properties.getProperty("kdiscoVersion"))
	}
}
