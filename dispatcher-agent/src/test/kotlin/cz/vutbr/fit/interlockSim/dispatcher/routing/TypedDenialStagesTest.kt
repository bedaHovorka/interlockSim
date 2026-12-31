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
import assertk.assertions.isInstanceOf
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandOutcomeText
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.SetRouteTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The typed denial at each stage, as the LLM reads it on V2 (Issue #1630, acceptance "tests at O, N and D for one
 * code of each stage"): at O the pre-check refusal is the tool result in the #1463 line shape; at N the routing
 * thread's refusal reaches the next cycle message headed by the tool name and the model's own arguments; at D a
 * refused release reaches it with the end word `refused (nothing changed)`. The `PRECONDITION_CHANGED` refusal at D
 * of a wired run is pinned by `V2ToolsWiredRunCiTest`.
 */
@DisplayName("The typed denial reaches the LLM at O, N and D on V2 (Issue #1630)")
@Timeout(20, unit = TimeUnit.SECONDS)
class TypedDenialStagesTest {
	private var tick = 1L

	/** At O the snapshot knows no train; from N on it holds route R7 of train T1, not entered. */
	private var snapshot = DispatchLoopSnapshot.EMPTY.copy(tick = tick)
	private val pipeline = RoutedPipeline(snapshotSource = { snapshot }, routeTable = RouteTable.EMPTY)
	private val published = mutableListOf<AppliedOutcome>()
	private val refusal =
		Denial.Plain(
			DenialCode.RELEASE_REFUSED,
			"Route release of 'T1' refused: the route cannot be cut right after the block(s) the train stands on, " +
				"so nothing was freed and no signal was reset; this clears only when the train moves"
		)
	private val actuator =
		mockk<NetworkActuatorPort>(relaxed = true) {
			every { releaseRouteById(any()) } returns RouteRelease(false, emptyList(), refused = refusal)
		}
	private val applier =
		DispatchDecisionApplier(
			queue = DirectDecisionHandOff(),
			networkActuator = actuator,
			onApproveTrain = admitting(),
			correlationMap = CommandCorrelationMap(),
			outcomeSink = { published += it },
			snapshotSource = { snapshot },
			routed = pipeline,
			routeTable = RouteTable.EMPTY
		)

	@AfterEach
	fun close() = pipeline.close()

	/** Hands [command] over as one LLM cycle and runs drains until the next cycle message has an outcome for it. */
	private fun cycle(command: HighLevelCommand): AppliedOutcome.CommandOutcome {
		pipeline.handOff.postCommands(listOf(command), ActionAuthor.LLM)
		pipeline.handOff.handOverCycle(tick, emptyList(), ActionAuthor.LLM, "")
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (published.isEmpty() && System.nanoTime() < deadline) {
			Thread.sleep(5)
			tick++
			snapshot = snapshot.copy(tick = tick)
			applier.onControlStep()
		}
		return published.single() as AppliedOutcome.CommandOutcome
	}

	@Test
	fun `at O the pre-check refusal is the tool result in the 1463 line shape`() {
		val result =
			runBlocking {
				SetRouteTool(SinkHolder(), V2ToolInputs(RouteTable.EMPTY, { snapshot }))
					.execute(mapOf("train" to "T9", "target" to "S2"))
			}

		assertThat(result).isInstanceOf(ToolResult.Error::class)
		assertThat((result as ToolResult.Error).message).startsWith("REFUSED (UNKNOWN_TRAIN, NEVER) — ")
	}

	@Test
	fun `at N the routing thread's refusal reaches the next cycle message headed by the call`() {
		pipeline.start()

		val outcome = cycle(HighLevelCommand.SetRoute("T9", "S2"))

		assertThat(outcome.denial?.code).isEqualTo(DenialCode.UNKNOWN_TRAIN)
		assertThat("${outcome.call}: ${CommandOutcomeText.of(outcome)}")
			.startsWith("set_route(T9, S2): REFUSED (UNKNOWN_TRAIN, NEVER) — ")
	}

	@Test
	fun `at D a refused release reaches the next cycle message with the end word refused`() {
		snapshot =
			snapshot.copy(
				snapshot =
					SimulationSnapshot.EMPTY.copy(routes = listOf(RouteReading("R7", "T1", "S1", "S2", listOf("x"), false)))
			)
		pipeline.start()

		val outcome = cycle(HighLevelCommand.CancelRoute("R7"))

		assertThat(outcome.denial?.code).isEqualTo(DenialCode.RELEASE_REFUSED)
		val line = "${outcome.call}: ${CommandOutcomeText.of(outcome)}"
		assertThat(line).startsWith("cancel_route(R7): REFUSED (RELEASE_REFUSED, WAIT) — ")
		assertThat(line.endsWith(CommandOutcomeText.REFUSED_NOTHING_CHANGED), name = line).isEqualTo(true)
	}
}
