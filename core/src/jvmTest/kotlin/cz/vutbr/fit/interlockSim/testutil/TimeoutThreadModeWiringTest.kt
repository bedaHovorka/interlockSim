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
 * Tripwire (Issue #1849): `:core`'s test timeouts run the test method on a thread of its own, so a test
 * that ignores an interrupt still fails by name. JUnit ignores an unknown property name without an error,
 * so a renamed constant or a dropped build wiring would silently fall back to waiting for the test to
 * return; this test fails instead. The property line lives in `core/build.gradle.kts`.
 */
class TimeoutThreadModeWiringTest {
	@Test
	fun `the thread-mode property of the build wiring reaches this test JVM`() {
		// The spelled name pins the build script against a JUnit constant rename it must follow.
		assertThat(Timeout.DEFAULT_TIMEOUT_THREAD_MODE_PROPERTY_NAME)
			.isEqualTo("junit.jupiter.execution.timeout.thread.mode.default")
		assertThat(System.getProperty(Timeout.DEFAULT_TIMEOUT_THREAD_MODE_PROPERTY_NAME))
			.isEqualTo("SEPARATE_THREAD")
	}
}
