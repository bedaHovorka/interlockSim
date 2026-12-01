/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.dispatcher.agents.ActionAuthor
import org.junit.jupiter.api.Test

/**
 * The minimal run JSON of a run the engine-liveness trigger of the run watchdog ended and that did not return
 * within the grace period (Issue #1485): end cause, last simulated time, run identity, partial railway figures
 * and the watchdog's one act.
 */
class EngineStalledSnapshotTest {
	private val params =
		RunParameters(tickPeriodMs = 0L, historyN = 0, temperature = 0.28, maxActionsPerTick = 3, model = "m", seed = 7L)

	@Test
	fun `the recorder's minimal snapshot carries the cause, the stall time, the run identity and the watchdog act`() {
		val recorder = DefaultDispatcherRunRecorder(runId = "run-7", arm = DispatcherArm.LLM_TOOL_CALLING, params = params)
		val partial = RailwayOutcome(journeysCompleted = 2L, conflicts = 0L, unresolvedAtRunEnd = 1L)

		val snapshot = recorder.engineStalledSnapshot(STALLED_AT, partial)

		assertThat(snapshot.endCause).isEqualTo(RunEndCause.ENGINE_STALLED)
		assertThat(snapshot.completedNaturally).isFalse()
		assertThat(snapshot.runId).isEqualTo("run-7")
		assertThat(snapshot.arm).isEqualTo(DispatcherArm.LLM_TOOL_CALLING)
		assertThat(snapshot.params).isEqualTo(params)
		assertThat(snapshot.commandSource).isEqualTo(CommandSource.forArm(DispatcherArm.LLM_TOOL_CALLING, "m"))
		assertThat(snapshot.railwayOutcome.journeysCompleted).isEqualTo(2L)
		assertThat(snapshot.railwayOutcome.unresolvedAtRunEnd).isEqualTo(1L)
		assertThat(snapshot.railwayOutcome.endTime).isEqualTo(STALLED_AT)
		assertThat(snapshot.railwayOutcome.endTimeReached).isEqualTo(false)
		assertThat(snapshot.railwayOutcome.trainsExited, name = "a figure the snapshot did not measure").isNull()
		assertThat(snapshot.actionsByAuthor[ActionAuthor.WATCHDOG.name]).isEqualTo(1L)
		assertThat(snapshot.countedAutomatics).isEqualTo(mapOf(CountedAutomatic.WATCHDOG_STOP.name to 1L))
		assertThat(snapshot.latencyP50Ms, name = "a figure the stalled run never reported").isNull()
	}

	@Test
	fun `the minimal snapshot does not finish the recorder`() {
		val recorder = DefaultDispatcherRunRecorder(runId = "run-8", arm = DispatcherArm.RULE_BASED, params = params)

		recorder.engineStalledSnapshot(STALLED_AT, RailwayOutcome.UNMEASURED)

		assertThat(recorder.finish(RunEndCause.NATURAL_COMPLETION).endCause).isEqualTo(RunEndCause.NATURAL_COMPLETION)
	}

	private companion object {
		const val STALLED_AT = 42.0
	}
}
