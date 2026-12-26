/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEqualTo
import kotlinx.coroutines.yield
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test

/**
 * Pins that JUnit runs `suspend` test functions in this module (new in JUnit 6, Issue #1823).
 *
 * JUnit 5 did not run such a function and did not fail, so the check of the counter stands in [bodyRan].
 * JUnit needs `kotlin-reflect` and `kotlinx-coroutines-core` on the test runtime classpath for this.
 */
class SuspendTestFunctionTest {
	@Test
	suspend fun `a suspend test function runs past its suspension point`() {
		yield()
		completedBodies++
	}

	companion object {
		private var completedBodies = 0

		@JvmStatic
		@AfterAll
		fun bodyRan() {
			assertThat(completedBodies).isEqualTo(1)
		}
	}
}
