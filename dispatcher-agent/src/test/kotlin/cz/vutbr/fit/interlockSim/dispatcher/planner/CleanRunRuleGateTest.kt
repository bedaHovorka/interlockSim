/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.sweep.abortedSnapshot
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Path

/**
 * The run and arm gate of [RunReportAggregator] judges a run in the scope of [CleanRunRule] (command source `LLM`
 * or `SCRIPTED`) by that rule, not by `c7Clean` (Issue #1619, row a; the `CleanRunRule` KDoc: "SP6 moves the gate
 * to this rule"). `c7Clean` does not see an `OPERATOR` action, so a SEMI_AUTO run could pass it; a clean run is
 * autonomous. A run outside the scope keeps today's `c7Clean` term, so the rule-based control arm keeps its
 * verdict (the #895 "10 / 0 FAIL" lesson).
 */
@DisplayName("The run and arm gate reads the clean-run rule for LLM and scripted runs (Issue #1619)")
class CleanRunRuleGateTest {
	private val store =
		mockk<RunSnapshotStore> {
			every { readAll(any<Path>()) } returns emptyList()
			every { write(any()) } throws UnsupportedOperationException("test-only store")
		}
	private val aggregator = RunReportAggregator(store)

	private val params =
		RunParameters(
			tickPeriodMs = 0L,
			historyN = 0,
			temperature = 0.28,
			maxActionsPerTick = 3,
			model = MODEL,
			seed = null
		)

	private fun outcome(
		author: ActionAuthor,
		tickIndex: Long
	): ActionOutcome =
		ActionOutcome(
			phase = ActionPhase.APPLIED,
			rejection = null,
			applyFailure = null,
			authored =
				AuthoredAction(author = author, reason = "test", decisionKind = "RequestRoute", tickIndex = tickIndex)
		)

	/** A naturally completed LLM run of three acting cycles, plus [operatorActions] SEMI_AUTO approvals. */
	private fun llmRun(
		runId: String = "llm",
		operatorActions: Int = 0,
		source: CommandSource? = null
	): DispatcherRunSnapshot =
		DefaultDispatcherRunRecorder(runId = runId, arm = DispatcherArm.LLM_TOOL_CALLING, params = params)
			.apply {
				source?.let(::recordCommandSource)
				repeat(LLM_CYCLES) { index ->
					onTick(TickRecord(TickOutcome.LLM_ACTIONS, simTime = index.toDouble()))
					onActionOutcome(outcome(ActionAuthor.LLM, tickIndex = index.toLong()))
				}
				repeat(operatorActions) { onActionOutcome(outcome(ActionAuthor.OPERATOR, tickIndex = 0L)) }
			}.finish(RunEndCause.NATURAL_COMPLETION)

	@Test
	fun `a clean LLM run passes the run gate`() {
		val snapshot = llmRun()

		assertThat(CleanRunRule.isClean(snapshot)).isTrue()
		assertThat(aggregator.runPassed(snapshot)).isTrue()
	}

	@Test
	fun `an LLM run with one OPERATOR action is c7Clean but fails the run gate`() {
		val snapshot = llmRun(operatorActions = 1)

		assertThat(snapshot.c7Clean, name = "c7Clean does not see an OPERATOR action").isTrue()
		assertThat(aggregator.runPassed(snapshot)).isFalse()
	}

	@Test
	fun `a scripted run with one OPERATOR action fails the run gate`() {
		val scripted = CommandSource(CommandSourceKind.SCRIPTED, "scripted-twin")

		assertThat(aggregator.runPassed(llmRun(source = scripted))).isTrue()
		assertThat(aggregator.runPassed(llmRun(source = scripted, operatorActions = 1))).isFalse()
	}

	@Test
	fun `one OPERATOR action fails the arm gate even when nine runs pass`() {
		val runs = (1..9).map { llmRun(runId = "clean-$it") } + llmRun(runId = "semi-auto", operatorActions = 1)

		val report = aggregator.aggregate(runs)

		assertThat(report.runCount).isEqualTo(10)
		assertThat(report.passingRuns).isEqualTo(9)
		assertThat(report.allC7Clean, name = "the report column still reads c7Clean").isTrue()
		assertThat(report.gatePassed).isFalse()
	}

	/**
	 * Ruling 2026-12-18 (traffic-simulation-expert): the arm's all-runs clean term judges correctness only. A run
	 * that ended early (here a timed-out child the sweep replaced by `abortedSnapshot`) fails only its own pass.
	 */
	@Test
	fun `nine clean LLM runs and one timed-out run pass the arm gate`() {
		val aborted =
			abortedSnapshot("timed-out", DispatcherArm.LLM_TOOL_CALLING, params, RunEndCause.TIMEOUT_ABORT)
		val runs = (1..9).map { llmRun(runId = "clean-$it") } + aborted

		val report = aggregator.aggregate(runs)

		assertThat(aggregator.runPassed(aborted), name = "the aborted run does not pass").isFalse()
		assertThat(report.runCount).isEqualTo(10)
		assertThat(report.passingRuns).isEqualTo(9)
		assertThat(report.gatePassed).isTrue()
	}

	@Test
	fun `nine clean LLM runs and one completed run with an OPERATOR action fail the arm gate`() {
		val runs = (1..9).map { llmRun(runId = "clean-$it") } + llmRun(runId = "operator", operatorActions = 1)

		val report = aggregator.aggregate(runs)

		assertThat(report.passingRuns).isEqualTo(9)
		assertThat(report.gatePassed).isFalse()
	}

	/** An arm FAIL from the clean term is explained in the report: the run and the rule's violations it failed. */
	@Test
	fun `the report names each run that fails the arm clean term and its violations`() {
		val aborted =
			abortedSnapshot("timed-out", DispatcherArm.LLM_TOOL_CALLING, params, RunEndCause.TIMEOUT_ABORT)
		val runs = (1..8).map { llmRun(runId = "clean-$it") } + llmRun(runId = "operator", operatorActions = 1) + aborted

		val markdown = aggregator.renderMarkdown(listOf(aggregator.aggregate(runs)))

		assertThat(markdown.lines())
			.contains("- Clean term failed: run `operator` (LLM_TOOL_CALLING): COUNTED_AUTHOR_ACTED")
		assertThat(markdown, name = "a run that ended early fails only its own pass").doesNotContain("`timed-out`")
		assertThat(aggregator.renderMarkdown(listOf(aggregator.aggregate((1..10).map { llmRun(runId = "c-$it") }))))
			.doesNotContain("Clean term failed")
	}

	@Test
	fun `ten clean LLM runs pass the arm gate`() {
		val report = aggregator.aggregate((1..10).map { llmRun(runId = "clean-$it") })

		assertThat(report.gatePassed).isTrue()
	}

	/**
	 * The rule-based control arm of an #895-shape report: ten runs, eleven exits each, actionable rate 0, and
	 * RULE_BASED actions, which the clean-run rule counts. It is out of the rule's scope (C15 of #1475), so its
	 * per-run and arm verdict stays PASS.
	 *
	 * This is the #1619 control-arm pin: #1619 places it in `RunReportAggregatorTest`; it lives here, with a
	 * synthesized fixture, beside the other gate tests of the issue.
	 */
	@Test
	fun `the rule-based control arm of an 895-shape report keeps PASS per run and per arm`() {
		val control =
			(1..10).map {
				runSnapshot(
					runId = "control-$it",
					arm = DispatcherArm.RULE_BASED,
					llmSuccessRate = 0.0,
					actionableTickRate = 0.0,
					authorCounts = mapOf(ActionAuthor.RULE_BASED to RULE_BASED_ACTIONS),
					railwayOutcome = RailwayOutcome(journeysCompleted = 11L, trainsEntered = 15L, trainsExited = 11L)
				).copy(commandSource = CommandSource.forArm(DispatcherArm.RULE_BASED, ""))
			}

		assertThat(CleanRunRule.isClean(control.first()), name = "out of the rule's scope").isFalse()
		control.forEach { assertThat(aggregator.runPassed(it), name = it.runId).isTrue() }
		val report = aggregator.aggregate(control)
		assertThat(report.passingRuns).isEqualTo(10)
		assertThat(report.gatePassed).isTrue()
	}

	/** A file written before the command source existed has no scope to read and keeps today's term. */
	@Test
	fun `a run with no recorded command source keeps the c7Clean term`() {
		val old = runSnapshot(arm = DispatcherArm.LLM_TOOL_CALLING, authorCounts = mapOf(ActionAuthor.OPERATOR to 1L))

		assertThat(old.commandSource).isEqualTo(null)
		assertThat(aggregator.runPassed(old)).isTrue()
		assertThat(aggregator.runPassed(old.copy(c7Clean = false))).isFalse()
	}

	/** One scope set: the rule's own [CleanRunRule.SCOPE] decides which runs the gate judges by the rule. */
	@Test
	fun `the gate judges by the rule exactly the command sources of the rule's scope`() {
		assertThat(CleanRunRule.SCOPE).isEqualTo(setOf(CommandSourceKind.LLM, CommandSourceKind.SCRIPTED))
		CommandSourceKind.entries.forEach { kind ->
			val semiAuto = llmRun(source = CommandSource(kind, "source"), operatorActions = 1)

			assertThat(semiAuto.c7Clean, name = "$kind c7Clean").isTrue()
			assertThat(aggregator.cleanTermPassed(semiAuto), name = kind.name).isEqualTo(kind !in CleanRunRule.SCOPE)
		}
	}

	private companion object {
		const val MODEL = "qwen2.5:7b-instruct"
		const val LLM_CYCLES = 3
		const val RULE_BASED_ACTIONS = 40L
	}
}
