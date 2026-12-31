/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.testutil

import assertk.assertThat
import assertk.assertions.isEqualTo
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * Tripwire (Issue #1935): every test method of `:desktop-ui` has a default timeout against a hang. JUnit ignores an
 * unknown property name without an error, so a dropped build wiring would leave the tests without a guard; this test
 * fails instead. The property line lives in `desktop-ui/build.gradle.kts`.
 */
class HangGuardWiringTest {
	@Test
	fun `the default timeout of the build wiring reaches this test JVM`() {
		assertThat(Timeout.DEFAULT_TESTABLE_METHOD_TIMEOUT_PROPERTY_NAME)
			.isEqualTo("junit.jupiter.execution.timeout.testable.method.default")
		assertThat(System.getProperty(Timeout.DEFAULT_TESTABLE_METHOD_TIMEOUT_PROPERTY_NAME))
			.isEqualTo("$HOLD_GUARD_SECONDS s")
	}
}
