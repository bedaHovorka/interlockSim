/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): ADR part 1 §5 C3, the routing thread never waits for a simulation-thread capture.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import org.junit.jupiter.api.Test

/**
 * `RoutingThreadNeverBlocksOnCaptureTest` of ADR part 1 ("Named tests", C3): with the simulation paused (no
 * control step runs, nothing is captured or published) the routing thread still finishes its batch on the
 * snapshot that is already published, and the batch commits at the first drain after the resume.
 */
class RoutingThreadNeverBlocksOnCaptureTest {
	@Test
	fun `the routing thread finishes its batch on the held snapshot while the simulation is paused`() {
		RoutingHarness().use { harness ->
			harness.step()
			harness.step()
			val heldTick = harness.tick

			// Paused: the test thread runs no step from here until the batch is posted.
			harness.handOver("T1")
			assertThat(harness.awaitPosted(), name = "posted while paused").isTrue()

			assertThat(harness.tick, name = "the paused clock").isEqualTo(heldTick)
			assertThat(harness.admitted, name = "admitted while paused").isEmpty()
			assertThat(harness.snapshotReads, name = "published snapshot reads").isEqualTo(1)

			val d = harness.step()

			val stamp =
				harness.pipeline.stamps
					.stamps()
					.single()
			assertThat(stamp.snapshotTick, name = "N").isEqualTo(heldTick)
			assertThat(stamp.drainTick, name = "D").isEqualTo(d)
			assertThat(harness.admitted).containsExactly("T1")
		}
	}
}
