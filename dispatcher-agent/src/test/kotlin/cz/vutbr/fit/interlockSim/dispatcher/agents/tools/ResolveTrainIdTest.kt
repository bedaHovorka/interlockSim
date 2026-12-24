/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents.tools

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.RejectionCode
import cz.vutbr.fit.interlockSim.dispatcher.agents.EmittedActionSink
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPositionReading
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** The accepted short forms of a train name (agent-architect ruling on Issue #1828): `N` and `#N`, nothing else. */
@DisplayName("#1828 — a train written as #N resolves to the one matching train")
class ResolveTrainIdTest {
	@Test
	fun `#N resolves to the one known train with that number`() {
		assertThat(resolveTrainId("#1", setOf("Train #1", "Train #11"))).isEqualTo("Train #1")
		assertThat(resolveTrainId("#11", setOf("Train #1", "Train #11"))).isEqualTo("Train #11")
	}

	@Test
	fun `an unknown and an ambiguous #N are refused`() {
		assertThat(resolveTrainId("#1", setOf("Train #11")), name = "unknown").isNull()
		assertThat(resolveTrainId("#1", emptySet()), name = "no train").isNull()
		assertThat(resolveTrainId("#1", setOf("Train #1", "Shunt #1")), name = "ambiguous").isNull()
	}

	@Test
	fun `no other form with a hash is accepted`() {
		listOf("#", "##1", "#@1", "#x", "# 1", " #1", "#1 ", "#1\n", "train #1", "#-1", "#1x").forEach {
			assertThat(resolveTrainId(it, setOf("Train #1", "Train #11")), name = "'$it'").isNull()
		}
	}

	@Test
	fun `an exact name wins and the bare number stays accepted`() {
		assertThat(resolveTrainId("Train #1", setOf("Train #1", "Shunt #1")), name = "exact").isEqualTo("Train #1")
		assertThat(resolveTrainId("#1", setOf("#1", "Train #1")), name = "exact short name").isEqualTo("#1")
		assertThat(resolveTrainId("1", setOf("Train #1", "Train #11")), name = "bare number").isEqualTo("Train #1")
		assertThat(resolveTrainId("1", setOf("Train #1", "Shunt #1")), name = "ambiguous number").isNull()
	}

	@Test
	fun `approve_train of #N emits the canonical name of the queued train on V1 and V2`() {
		listOf(false, true).forEach { v2 ->
			val emitted = mutableListOf<DispatchAction>()
			val holder = SinkHolder(EmittedActionSink { emitted += it })

			val result = approve(holder, "#2", queued = listOf("Train #2"), active = listOf("Train #1"), v2 = v2)

			assertThat(result, name = "V2 $v2").isInstanceOf<ToolResult.Success>()
			assertThat(emitted.toList(), name = "V2 $v2").isEqualTo(listOf(DispatchAction.ApproveTrain("Train #2")))
		}
	}

	@Test
	fun `approve_train of #N for a running train is TRAIN_ALREADY_ACTIVE on V1 and V2`() {
		listOf(false, true).forEach { v2 ->
			val result = approve(SinkHolder(), "#1", queued = listOf("Train #2"), active = listOf("Train #1"), v2 = v2)

			assertThat((result as ToolResult.Error).rejection, name = "V2 $v2").isEqualTo(RejectionCode.TRAIN_ALREADY_ACTIVE)
		}
	}

	@Test
	fun `approve_train refuses an unknown and an ambiguous #N as UNKNOWN_TRAIN on V1 and V2`() {
		listOf(false, true).forEach { v2 ->
			val unknown = approve(SinkHolder(), "#9", listOf("Train #2"), listOf("Train #1"), v2)
			val ambiguous = approve(SinkHolder(), "#2", listOf("Train #2", "Shunt #2"), listOf("Train #1"), v2)

			listOf(unknown, ambiguous).forEach {
				assertThat((it as ToolResult.Error).rejection, name = "V2 $v2").isEqualTo(RejectionCode.UNKNOWN_TRAIN)
			}
		}
	}

	private fun approve(
		holder: SinkHolder,
		trainId: String,
		queued: List<String>,
		active: List<String>,
		v2: Boolean
	): ToolResult {
		val sensor =
			mockk<DispatchLoopSensorPort> {
				every { getQueuedTrains() } returns queued.map { QueuedTrainObservation(it, "B", "A") }
			}
		val perception =
			mockk<NetworkPerceptionPort> {
				every { snapshot() } returns
					SimulationSnapshot.EMPTY.copy(
						trainPositions = active.map { TrainPositionReading(it, 0.0, 0.0, 0.0, null) }
					)
			}
		val tool = ApproveTrainTool(holder, sensor, perception, typedRefusals = v2)
		return runBlocking { tool.execute(mapOf("trainId" to trainId)) }
	}
}
