/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.dispatcher.planner.AuthoredAction
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * The run-health lines of the dashboard (Issue #1622, ruling F4 wording), formatted from a fixture run snapshot and
 * the run's one end cause. Headless: pure formatting, no Swing.
 */
class RunHealthTextTest {
	companion object {
		/** An LLM run with three LLM actions and the given counted automatics, finished with [cause]. */
		fun llmSnapshot(
			cause: RunEndCause,
			automatics: Map<CountedAutomatic, Long> = emptyMap()
		): DispatcherRunSnapshot =
			DefaultDispatcherRunRecorder(
				runId = "run-health",
				arm = DispatcherArm.LLM_TOOL_CALLING,
				params = RunParameters(0L, 0, 0.28, 3, "qwen2.5:7b-instruct", null)
			).apply {
				repeat(3) { index ->
					onTick(TickRecord(TickOutcome.LLM_ACTIONS, simTime = index.toDouble()))
					onActionOutcome(
						ActionOutcome(
							phase = ActionPhase.APPLIED,
							denial = null,
							authored =
								AuthoredAction(
									author = ActionAuthor.LLM,
									reason = "test",
									decisionKind = "RequestRoute",
									tickIndex = index.toLong()
								)
						)
					)
				}
				onCountedAutomatics(automatics)
			}.finish(cause)
	}

	private val unclean =
		mapOf(
			CountedAutomatic.EXPIRY_WHOLE_HOLDING to 2L,
			CountedAutomatic.EXPIRY_ON_REQUEST to 1L,
			CountedAutomatic.SWEEP_STALE to 1L,
			CountedAutomatic.SWEEP_PHANTOM to 1L
		)

	@Test
	fun `a run with expiries, sweeps and a watchdog end shows both lines`() {
		val text = RunHealthText.of(llmSnapshot(RunEndCause.ENGINE_STALLED, unclean), RunEndCause.ENGINE_STALLED)

		assertThat(text.run).isEqualTo("Run not clean: 3 expiries, 2 sweeps")
		assertThat(text.failure).isEqualTo("Failed: engine stalled (watchdog)")
		assertThat(checkNotNull(text.runDetail)).contains("NOT_NATURAL_COMPLETION")
		assertThat(checkNotNull(text.runDetail)).contains("COUNTED_AUTHOR_ACTED")
		assertThat(checkNotNull(text.runDetail)).contains("EXPIRY")
	}

	@Test
	fun `the run line counts at least the acts the GUI saw`() {
		// A timed-out run-end hand-off freezes 0 expiries; the acts the Warnings tab saw are a lower bound.
		val observed = mapOf(CountedAutomatic.EXPIRY_OCCUPYING_TAIL to 3L, CountedAutomatic.SWEEP_STALE to 1L)
		val snapshot = llmSnapshot(RunEndCause.MANUAL_STOP, mapOf(CountedAutomatic.SWEEP_STALE to 2L))

		val text = RunHealthText.of(snapshot, RunEndCause.MANUAL_STOP, observed)

		assertThat(text.run).isEqualTo("Run not clean: 3 expiries, 2 sweeps")
	}

	@Test
	fun `a clean finished run shows Run clean and no failure`() {
		val text = RunHealthText.of(llmSnapshot(RunEndCause.NATURAL_COMPLETION), RunEndCause.NATURAL_COMPLETION)

		assertThat(text.run).isEqualTo("Run clean")
		assertThat(text.runDetail).isNull()
		assertThat(text.failure).isEqualTo("")
	}

	@Test
	fun `an unclean run with no automatic explains itself in the tooltip, not the text`() {
		val text = RunHealthText.of(llmSnapshot(RunEndCause.MANUAL_STOP), RunEndCause.MANUAL_STOP)

		assertThat(text.run).isEqualTo("Run not clean: 0 expiries, 0 sweeps")
		assertThat(checkNotNull(text.runDetail)).contains("NOT_NATURAL_COMPLETION")
		assertThat(text.failure, name = "a manual stop is no failure").isEqualTo("")
	}

	@Test
	fun `the idle and failure-bound causes have their own lines`() {
		assertThat(RunHealthText.of(null, RunEndCause.DISPATCHER_IDLE).failure).isEqualTo("Failed: dispatcher idle")
		assertThat(RunHealthText.of(null, RunEndCause.DISPATCHER_FAILURE_BOUND).failure)
			.isEqualTo("Failed: dispatcher failure bound")
	}

	@Test
	fun `a cause with no line of its own shows its enum name`() {
		assertThat(RunHealthText.of(null, RunEndCause.ENGINE_RETRY_BOUND).failure)
			.isEqualTo("Failed: ENGINE_RETRY_BOUND")
		assertThat(RunHealthText.of(null, RunEndCause.STARVED).failure).isEqualTo("Failed: STARVED")
	}

	@ParameterizedTest
	@EnumSource(RunEndCause::class)
	fun `every end cause gets a line, and only the two good ends leave it empty`(cause: RunEndCause) {
		val failure = RunHealthText.of(null, cause).failure
		val good = cause == RunEndCause.NATURAL_COMPLETION || cause == RunEndCause.MANUAL_STOP

		assertThat(failure.isEmpty()).isEqualTo(good)
	}

	@Test
	fun `while the run goes there is no failure line and every figure is a dash`() {
		val text = RunHealthText.RUNNING

		assertThat(text.run).isEqualTo("Run: –")
		assertThat(text.failure).isEqualTo("")
		assertThat(text.p95Dn).isEqualTo("p95 D−N: –")
		assertThat(text.p95Do).isEqualTo("p95 D−O: –")
		assertThat(text.staleRefusals).isEqualTo("Stale refusals: –")
		assertThat(text.commitRefusals).isEqualTo("Commit refusals: –")
	}

	@Test
	fun `a run with no dispatcher shows Run dash`() {
		assertThat(RunHealthText.of(null, RunEndCause.NATURAL_COMPLETION).run).isEqualTo("Run: –")
	}

	@Test
	fun `a run with no command source and another violation shows the violations, not Run dash`() {
		val ruleBased = llmSnapshot(RunEndCause.MANUAL_STOP, unclean).copy(commandSource = null)

		val text = RunHealthText.of(ruleBased, RunEndCause.MANUAL_STOP)

		assertThat(text.run).isEqualTo("Run not clean: 3 expiries, 2 sweeps")
		assertThat(checkNotNull(text.runDetail)).contains("NO_COMMAND_SOURCE")
		assertThat(checkNotNull(text.runDetail)).contains("NOT_NATURAL_COMPLETION")
	}

	@Test
	fun `a run out of the clean rule's scope shows Run dash`() {
		val ruleBased = llmSnapshot(RunEndCause.NATURAL_COMPLETION).copy(commandSource = null)

		assertThat(RunHealthText.of(ruleBased, RunEndCause.NATURAL_COMPLETION).run).isEqualTo("Run: –")
	}

	@Test
	fun `the routing-thread figures show the fixture's values`() {
		val snapshot =
			llmSnapshot(RunEndCause.NATURAL_COMPLETION).copy(
				drainLagDnDistribution = mapOf("0" to 18L, "1" to 1L, "3" to 1L),
				drainLagDoDistribution = mapOf("1" to 10L, "2" to 9L, "4" to 1L),
				staleRefusalsByAuthor = mapOf("LLM" to 2L, "OPERATOR" to 1L),
				commitRefusalsByCode = mapOf("ROUTE_CONFLICT" to 4L, "UNKNOWN_TRAIN" to 1L)
			)

		val text = RunHealthText.of(snapshot, RunEndCause.NATURAL_COMPLETION)

		assertThat(text.p95Dn).isEqualTo("p95 D−N: 1 ticks")
		assertThat(text.p95Do).isEqualTo("p95 D−O: 2 ticks")
		assertThat(text.staleRefusals).isEqualTo("Stale refusals: 3")
		assertThat(text.commitRefusals).isEqualTo("Commit refusals: 5")
	}

	@Test
	fun `a run without the routing thread shows dashes, never 0`() {
		// The recorder leaves the D - N and D - O distributions null without the routing thread; a file with no
		// refusal maps (before their schema) reads like it.
		val inline =
			llmSnapshot(RunEndCause.NATURAL_COMPLETION).copy(staleRefusalsByAuthor = null, commitRefusalsByCode = null)
		val text = RunHealthText.of(inline, RunEndCause.NATURAL_COMPLETION)

		assertThat(text.p95Dn).isEqualTo("p95 D−N: –")
		assertThat(text.p95Do).isEqualTo("p95 D−O: –")
		assertThat(text.staleRefusals).isEqualTo("Stale refusals: –")
		assertThat(text.commitRefusals).isEqualTo("Commit refusals: –")
	}

	@Test
	fun `the p95 is the nearest rank of the histogram, for odd and even counts and an empty one`() {
		// 20 values: rank ceil(0.95 * 20) = 19 -> the 19th smallest.
		assertThat(RunHealthText.p95(mapOf("0" to 18L, "5" to 1L, "9" to 1L))).isEqualTo(5L)
		// 21 values: rank ceil(0.95 * 21) = 20 -> the 20th smallest.
		assertThat(RunHealthText.p95(mapOf("0" to 19L, "5" to 1L, "9" to 1L))).isEqualTo(5L)
		assertThat(RunHealthText.p95(mapOf("0" to 1L))).isEqualTo(0L)
		assertThat(RunHealthText.p95(mapOf("2" to 1L, "7" to 1L, "1" to 1L))).isEqualTo(7L)
		assertThat(RunHealthText.p95(emptyMap())).isNull()
		assertThat(RunHealthText.p95(null)).isNull()
	}
}
