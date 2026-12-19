/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isLessThanOrEqualTo
import cz.vutbr.fit.interlockSim.command.replay.RailwayEventKind
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.Test
import kotlin.math.abs

/**
 * The simulated time the GUI shows for an R9 breach entry (Issue #1622, ruling F1): D × the control step of the
 * recording's header. On a routed run every drained command's mapped time lies within one control step of the
 * railway event its drain recorded (a COMMIT, or a DENY for a refusal).
 */
class DrainTickSimTimeTest : DispatcherKoinTestBase() {
	@Test
	fun `D times the control step lies within one step of the drain's railway event`() {
		val recording = RoutedReplayRuns().recordWithDelays(seed = 3L)
		val step = recording.header.controlStepSimSeconds
		val drains =
			recording.outcome.events.filter { it.kind == RailwayEventKind.COMMIT || it.kind == RailwayEventKind.DENY }

		assertThat(recording.commands.size, name = "drained commands").isGreaterThan(0)
		assertThat(drains.size, name = "one drain event per command").isEqualTo(recording.commands.size)
		recording.commands.zip(drains).forEach { (command, event) ->
			assertThat(abs(recording.drainSimTime(command) - event.simTime), name = "seq ${command.seq}")
				.isLessThanOrEqualTo(step)
		}
	}
}
