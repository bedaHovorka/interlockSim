/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRecheck
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.admitting
import kotlin.test.Test

/**
 * `EmergencyChannelRestrictingOnlyTest` (command-model ADR part 2 §2.6, case E0 of the #1484 ruling): the emergency
 * channel accepts only `EmergencyCancel` and `EmergencyHold`. Every other command that reaches it, by replay or
 * decoding, and a lone release are refused `DROPPED_INVALID` (COMMIT, NEVER) and change nothing: a proceed command
 * (a route), `release_hold`, `renew_route`, a switch command and a lone release.
 */
class EmergencyChannelRestrictingOnlyTest {
	private val calls = mutableListOf<String>()
	private val actuator: NetworkActuatorPort =
		object : NetworkActuatorPort {
			override fun requestRoute(
				trainName: String,
				fromEndpointName: String,
				toEndpointName: String,
				recheck: RouteRecheck?
			): RouteRequestResult {
				calls += "requestRoute"
				return RouteRequestResult.Reserved(trainName, 1)
			}

			override fun releaseRoute(trainName: String): Boolean {
				calls += "releaseRoute"
				return true
			}

			override fun setSwitchPosition(
				switchName: String,
				position: RailSwitch.Conf
			): Boolean {
				calls += "setSwitchPosition"
				return true
			}

			override fun setSignalAspect(
				semaphoreName: String,
				signal: Signal,
				trainName: String?
			): Boolean {
				calls += "setSignalAspect"
				return true
			}
		}
	private val executor = NetworkCommandExecutor(actuator, admitTrain = admitting { calls += "admit $it" })
	private val author = ActionAuthor.LLM

	private val notRestricting: List<LowLevelCommand> =
		listOf(
			LowLevelCommand.SetRoute("T1", "S1", "S2", "S1-S2", null, author = author, parentSeq = 0L),
			LowLevelCommand.RequestTrainRoute("T1", "A", "B", author, 0L),
			LowLevelCommand.ReleaseHold("T1", author, 0L),
			LowLevelCommand.RenewRoute("R1", author, 0L),
			LowLevelCommand.SetSwitch("V1", RailSwitch.Conf.MAIN, author, 0L),
			LowLevelCommand.ReleaseRoute("R1", author, 0L),
			LowLevelCommand.ReleaseTrainRoutes("T1", author, 0L),
			LowLevelCommand.AdmitTrain("T1", author, 0L),
			LowLevelCommand.Hold("T1", HoldRelease.OnRelease, author, 0L)
		)

	@Test
	fun `every command but EmergencyCancel and EmergencyHold is refused DROPPED_INVALID and changes nothing`() {
		notRestricting.forEach { command ->
			val result = executor.executeEmergency(command, drainTick = 4L)

			assertThat((result as CommitResult.Refused).denial.code, name = "${command::class.simpleName}")
				.isEqualTo(DenialCode.DROPPED_INVALID)
		}
		assertThat(calls, name = "port calls").isEmpty()
	}
}
