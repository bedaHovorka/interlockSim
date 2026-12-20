/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2

import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.RejectionCode
import cz.vutbr.fit.interlockSim.dispatcher.agents.EmittedActionSink
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptTokenEstimate
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ApproveTrainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPositionReading
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The V2 `approve_train` refusal (Issue #1723): a typed `REFUSED (code, class)` line within the 35-token refusal cap
 * (ADR part 2 §2.3), where the V1 text of [ApproveTrainTool] (a 76-token prose error for `TRAIN_ALREADY_ACTIVE`, the
 * one interface defect of the Order 8 R47 run) stays byte-equal.
 */
class ApproveTrainV2RefusalTest {
	private val emitted = mutableListOf<DispatchAction>()
	private val sinkHolder = SinkHolder(EmittedActionSink { emitted.add(it) })

	private fun sensor(vararg queued: String): DispatchLoopSensorPort {
		val observations = queued.map { QueuedTrainObservation(it, "B", "A") }
		return mockk {
			every { getQueuedTrains() } returns observations
		}
	}

	private fun perception(vararg active: String): NetworkPerceptionPort =
		mockk {
			every { snapshot() } returns
				SimulationSnapshot.EMPTY.copy(
					trainPositions = active.map { TrainPositionReading(it, 0.0, 0.0, 0.0, null) }
				)
		}

	private fun v2(
		sensor: DispatchLoopSensorPort,
		perception: NetworkPerceptionPort
	) = ApproveTrainTool(sinkHolder, sensor, perception, typedRefusals = true)

	private fun error(result: ToolResult): ToolResult.Error {
		assertThat(result).isInstanceOf<ToolResult.Error>()
		return result as ToolResult.Error
	}

	@Test
	fun `an already active train is refused with a typed line within the refusal cap`() {
		val tool = v2(sensor("Train #11", "Train #12"), perception("Train #10"))

		val refusal = error(runBlocking { tool.execute(mapOf("trainId" to "Train #10")) })

		assertThat(refusal.message).startsWith("REFUSED (TRAIN_ALREADY_ACTIVE, NEVER)")
		assertThat(refusal.message).isEqualTo(
			"REFUSED (TRAIN_ALREADY_ACTIVE, NEVER) — it is already running; approve only queued trains; " +
				"try: Train #11, Train #12"
		)
		assertThat(PromptTokenEstimate.of(refusal.message), name = "tokens of ${refusal.message}")
			.isLessThanOrEqualTo(REFUSAL_TOKENS)
		assertThat(refusal.rejection).isEqualTo(RejectionCode.TRAIN_ALREADY_ACTIVE)
		assertThat(refusal.denial).isNotNull().transform { it.code }.isEqualTo(DenialCode.TRAIN_ALREADY_ACTIVE)
		assertThat(emitted).hasSize(0)
	}

	@Test
	fun `an unknown train is refused with a typed line within the refusal cap`() {
		val tool = v2(sensor("Train #11"), perception("Train #10"))

		val refusal = error(runBlocking { tool.execute(mapOf("trainId" to "Train #99")) })

		assertThat(refusal.message).isEqualTo(
			"REFUSED (UNKNOWN_TRAIN, NEVER) — it is not in the queue; try: Train #11"
		)
		assertThat(PromptTokenEstimate.of(refusal.message)).isLessThanOrEqualTo(REFUSAL_TOKENS)
		assertThat(refusal.rejection).isEqualTo(RejectionCode.UNKNOWN_TRAIN)
		assertThat(emitted).hasSize(0)
	}

	@Test
	fun `a long queue is cut to three alternatives and stays within the refusal cap`() {
		val queued = (9_990..9_999).map { "Train #$it" }.toTypedArray()
		val tool = v2(sensor(*queued), perception("Train #9980"))

		val refusal = error(runBlocking { tool.execute(mapOf("trainId" to "Train #9980")) })

		assertThat(PromptTokenEstimate.of(refusal.message), name = refusal.message).isLessThanOrEqualTo(REFUSAL_TOKENS)
		assertThat(
			refusal.message
				.substringAfter("try: ")
				.split(", ")
				.size
		).isLessThanOrEqualTo(3)
	}

	@Test
	fun `an empty queue gives a refusal with no alternatives`() {
		val tool = v2(sensor(), perception("Train #10"))

		val refusal = error(runBlocking { tool.execute(mapOf("trainId" to "Train #10")) })

		assertThat(refusal.message).isEqualTo(
			"REFUSED (TRAIN_ALREADY_ACTIVE, NEVER) — it is already running; approve only queued trains"
		)
	}

	@Test
	fun `the V1 refusal text stays byte-equal`() {
		val port = sensor("Train #2")
		val v1 = ApproveTrainTool(sinkHolder, port, perception("Train #1"))

		val active = error(runBlocking { v1.execute(mapOf("trainId" to "Train #1")) })
		val unknown = error(runBlocking { v1.execute(mapOf("trainId" to "Ghost")) })

		assertThat(active.message).isEqualTo(
			"Train 'Train #1' is already active on the network — approve_train admits a train from the queue and " +
				"does nothing for one that is already running. Queued trains are: Train #2 Train 'Train #1' is " +
				"already ACTIVE. approve_train applies only to queued trains. Do not retry this call."
		)
		assertThat(unknown.message).isEqualTo(
			"Unknown trainId 'Ghost' — approve_train only accepts a train currently queued for admission. " +
				"Queued trains are: Train #2"
		)
		assertThat(active.denial).isEqualTo(null)
	}

	@Test
	fun `the V2 tool set wires the typed refusal and the V1 tool set does not`() {
		val registry = ToolGroupRegistry()
		val inputs = V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY })
		val v2Tool =
			registry
				.assembleV2Tools(inputs, sinkHolder, perception("Train #1"), sensor("Train #2"))
				.first { it.name == "approve_train" }
		val v1Tool =
			registry
				.assembleAllTools(emptySet(), sinkHolder, perception("Train #1"), sensor("Train #2"))
				.first { it.name == "approve_train" }

		val args = mapOf("trainId" to "Train #1")

		assertThat(error(runBlocking { v2Tool.execute(args) }).message).startsWith("REFUSED (TRAIN_ALREADY_ACTIVE")
		assertThat(error(runBlocking { v1Tool.execute(args) }).message).startsWith("Train 'Train #1' is already active")
	}

	private companion object {
		/** ADR part 2 §2.3 (amendment of 2026-12-14): a refusal body is at most 35 tokens. */
		const val REFUSAL_TOKENS = 35
	}
}
