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
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.RailwayEventKind
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.Test

/**
 * The simulated time the GUI shows for an R9 breach entry (Issues #1622, #1800): [CommandStreamRecording.drainSimTime].
 * On a routed run every drained command's mapped time is the time of the railway event its drain recorded (a COMMIT,
 * or a DENY for a refusal).
 */
class DrainSimTimeTest : DispatcherKoinTestBase() {
	@Test
	fun `the drain sim time of a command is the time of the drain's railway event`() {
		val recording = RoutedReplayRuns().recordWithDelays(seed = 3L)
		val drains =
			recording.outcome.events.filter { it.kind == RailwayEventKind.COMMIT || it.kind == RailwayEventKind.DENY }

		assertThat(recording.commands.size, name = "drained commands").isGreaterThan(0)
		assertThat(drains.size, name = "one drain event per command").isEqualTo(recording.commands.size)
		recording.commands.zip(drains).forEach { (command, event) ->
			assertThat(recording.drainSimTime(command), name = "seq ${command.seq}").isEqualTo(event.simTime)
		}
	}
}
