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
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandOutcomeText
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * `hold_train`, `release_hold` and `reroute` as V2 tools (Issue #1639, row (a)): each checks its command at O with
 * the translator's own pre-check ([cz.vutbr.fit.interlockSim.command.translate.CommandTranslator.preCheck]; the
 * rows at N are pinned in `:core`, `HoldTrainConflictRefusedTest`, `HoldClearOfNotAheadRefusedTest` and
 * `CommandTranslatorTest`), refuses a blank argument in-turn, and emits an accepted command unchanged through
 * [SinkHolder.tryEmitCommand], within the per-cycle cap. Each call's outcome line is headed by the call with the
 * model's own arguments.
 */
class HoldAndRerouteToolsTest : DispatcherKoinTestBase() {
	private val emitted = mutableListOf<HighLevelCommand>()
	private val holder = SinkHolder(maxActionsPerTick = 1).also { it.commandSink = { command -> emitted.add(command) } }
	private val inputs = V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY })

	/** The two queued trains [inputs] does not know: a call naming them passes the tool's name check (#1805). */
	private val queuedInputs =
		V2ToolInputs(
			RouteTable.EMPTY,
			{ DispatchLoopSnapshot.EMPTY.copy(queuedTrains = listOf("T1", "T2").map { QueuedTrainObservation(it, "B", "A") }) }
		)

	private fun call(
		tool: DomainTool,
		vararg args: Pair<String, String>
	): ToolResult = runBlocking { tool.execute(mapOf(*args)) }

	@Test
	fun `hold_train refuses an unknown train at O with the translator's code`() {
		val result =
			call(HoldTrainTool(holder, inputs), "train" to "T1", "for_train" to "T2", "clear_of" to "S1")

		assertThat((result as ToolResult.Error).denial?.code).isEqualTo(DenialCode.UNKNOWN_TRAIN)
		assertThat(emitted).isEmpty()
	}

	@Test
	fun `hold_train for itself is refused BLANK_ARGUMENT at O`() {
		val result =
			call(HoldTrainTool(holder, queuedInputs), "train" to "T1", "for_train" to "T1", "clear_of" to "S1")

		assertThat((result as ToolResult.Error).denial?.code).isEqualTo(DenialCode.BLANK_ARGUMENT)
	}

	@Test
	fun `reroute of an unknown train is refused at O`() {
		val result = call(RerouteTool(holder, inputs), "train" to "T1", "target" to "S2")

		assertThat((result as ToolResult.Error).denial?.code).isEqualTo(DenialCode.UNKNOWN_TRAIN)
	}

	@Test
	fun `a missing argument is refused in-turn and nothing is emitted`() {
		listOf(
			call(HoldTrainTool(holder, inputs), "train" to "T1", "for_train" to "T2"),
			call(RerouteTool(holder, inputs), "train" to "T1"),
			call(ReleaseHoldTool(holder, inputs))
		).forEach { assertThat(it).isInstanceOf(ToolResult.Error::class) }
		assertThat(emitted).isEmpty()
	}

	@Test
	fun `release_hold emits its command, and the per-cycle cap refuses the next action`() {
		val accepted = call(ReleaseHoldTool(holder, queuedInputs), "train" to "T1")
		val capped = call(ReleaseHoldTool(holder, queuedInputs), "train" to "T2")

		assertThat(accepted).isEqualTo(ToolResult.Success(ACCEPTED))
		assertThat(emitted).containsExactly(HighLevelCommand.ReleaseHold("T1"))
		assertThat((capped as ToolResult.Error).denial?.code).isEqualTo(DenialCode.ACTION_LIMIT_EXCEEDED)
	}

	@Test
	fun `each call is named with the model's own arguments`() {
		assertThat(CommandOutcomeText.callOf(HighLevelCommand.HoldTrain("T1", "T2", "S3")))
			.isEqualTo("hold_train(T1, T2, S3)")
		assertThat(CommandOutcomeText.callOf(HighLevelCommand.ReleaseHold("T1"))).isEqualTo("release_hold(T1)")
		assertThat(CommandOutcomeText.callOf(HighLevelCommand.Reroute("T1", "k2", "K7")))
			.isEqualTo("reroute(T1, k2, via K7)")
		assertThat(CommandOutcomeText.callOf(HighLevelCommand.Reroute("T1", "k2"))).isEqualTo("reroute(T1, k2)")
	}

	@Test
	fun `an echoed argument over 8 tokens is cut to at most 6 tokens and an ellipsis`() {
		val key = "S16→S-Vrs-3[SW65:BRANCH,SW68:MAIN]"
		val cut = CommandOutcomeText.echo(key)

		assertThat(cut).isEqualTo("S16→S-…")
		assertThat(CommandOutcomeText.echo("(60,20)-(61,20)")).isEqualTo("(60,20…")
		assertThat(CommandOutcomeText.echo("Train #9999")).isEqualTo("Train #9999")
		assertThat(CommandOutcomeText.echo("S_60_20")).isEqualTo("S_60_20")
	}
}
