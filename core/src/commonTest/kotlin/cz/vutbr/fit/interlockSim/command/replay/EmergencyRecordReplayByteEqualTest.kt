/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command.replay

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HighLevelCommandSource
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.LaggedReplayRuns
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import org.koin.core.component.get
import kotlin.test.Test

/**
 * The emergency record to replay roundtrip (Issue #1484 review, TSE finding 5): a scripted `shuntingLoop` run whose
 * source also gives an emergency `cancel_route` for the first live route is recorded, and its replay - the recorded
 * emergency command put back on the emergency channel at its drain - gives a byte-equal railway outcome.
 * `LaggedReplayRuns.repostEmergency` was the only seam of that path and no test drove it. commonTest, so linuxX64
 * runs it too; record and replay run one after the other on the test thread (kDisco F7).
 */
class EmergencyRecordReplayByteEqualTest : CommonKoinTestBase() {
	private val runs =
		LaggedReplayRuns(
			newContext = { CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked() },
			networkXml = NetworkResources.VYHYBNA_XML
		)

	/** The scripted two-train run, plus an emergency cancel of the first live route, given once. */
	private fun sourceWithEmergencyCancel(): HighLevelCommandSource {
		val base = ScriptedPlannerScripts.shuntingLoopTwoTrains()
		var cancelled = false
		return HighLevelCommandSource { observation ->
			val commands = base.commandsAt(observation)
			val route = observation.snapshot.routes.firstOrNull()
			if (cancelled || route == null) {
				commands
			} else {
				cancelled = true
				commands + HighLevelCommand.CancelRoute(route.routeId, emergency = true)
			}
		}
	}

	@Test
	fun `a run with an emergency cancel records the emergency command and replays byte-equal`() {
		val recording = runs.record(sourceWithEmergencyCancel(), lag = 0)

		val emergencyCommands = recording.commands.filter { it.command is LowLevelCommand.EmergencyCancel }
		val verdict = runs.replay(recording)

		assertThat(emergencyCommands.size, name = "recorded emergency commands").isEqualTo(1)
		assertThat(recording.commands.size, name = "recorded commands").isGreaterThan(emergencyCommands.size)
		assertThat(verdict, name = "verdict of the emergency replay").isInstanceOf(ReplayVerdict.Equal::class)
	}
}
