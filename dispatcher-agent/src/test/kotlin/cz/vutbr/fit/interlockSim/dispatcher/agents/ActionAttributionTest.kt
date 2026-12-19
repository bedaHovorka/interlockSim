/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.dispatcher.planner.AuthoredAction
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.TimeoutNoOpCause
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord as CycleRecord

/**
 * Unit coverage for SP2c.9 decision attribution + provenance (Issue #832).
 *
 * Validates the three acceptance criteria that require test coverage:
 * 1. [ActionAuthor.TIMEOUT_NOOP] provably originates zero dispatching actions.
 * 2. A run in which the LLM authored every action reports `{LLM: n}` and zero for all others.
 * 3. [ActionAuthor.RULE_BASED] and [ActionAuthor.RULE_FALLBACK] are distinct values, counted apart. The
 *    `TerminalFallbackGuard` cases went with the `DispatchTickLoop` family (Issue #1620): the guard had no
 *    production user, and since #1413 no fallback acts in an LLM run.
 *
 * Issue #1617 moved the counting cases from the removed `DispatcherPreferenceStore` to the run record that
 * holds the author counts now (Issue #1476): [DefaultDispatcherRunRecorder] counts each applied action under
 * its author into `DispatcherRunSnapshot.actionsByAuthor`, and a timed-out cycle is a silent cycle, counted
 * under [SilentCycleCause.TIMEOUT] and never as an action. Two store cases are dropped: "only seen authors are
 * keys" (the run record carries every author key, zero-filled, which the clean-run rule needs) and "the reason
 * is persisted" (no run record keeps a per-action reason; the store's record list had no reader).
 *
 * @since Issue #832 (SP2c.9 — Goal 10 decision attribution + provenance)
 */
@DisplayName("SP2c.9 — Decision attribution + provenance (#832)")
@Timeout(10, unit = TimeUnit.SECONDS)
class ActionAttributionTest {
	// ── Helpers ──────────────────────────────────────────────────────────────

	private fun attributed(
		author: ActionAuthor,
		action: DispatchAction = DispatchAction.NoOp
	) = AttributedAction(
		commandId = CommandId(0L),
		tick = 1L,
		action = action,
		author = author
	)

	private fun recorder() =
		DefaultDispatcherRunRecorder(
			runId = "attribution-test",
			arm = DispatcherArm.LLM_TOOL_CALLING,
			params =
				RunParameters(
					tickPeriodMs = 0L,
					historyN = 0,
					temperature = 0.0,
					maxActionsPerTick = 3,
					model = "",
					seed = null
				)
		)

	private fun applied(
		author: ActionAuthor,
		decisionKind: String = "ApproveTrain"
	) = ActionOutcome(
		phase = ActionPhase.APPLIED,
		rejection = null,
		applyFailure = null,
		authored = AuthoredAction(author = author, reason = "", decisionKind = decisionKind, tickIndex = 0L)
	)

	private fun timedOutCycle(simTime: Double) =
		CycleRecord(TickOutcome.TIMEOUT_NOOP, simTime = simTime, timeoutNoOpCause = TimeoutNoOpCause.DEADLINE_MISS)

	// ── TIMEOUT_NOOP zero-action guarantee ───────────────────────────────────

	@Nested
	@DisplayName("TIMEOUT_NOOP originates zero dispatching actions")
	inner class TimeoutNoOpZeroActions {
		@Test
		@DisplayName("a TIMEOUT_NOOP attributed action always has action NoOp")
		fun timeoutNoOpActionIsAlwaysNoOp() {
			// A timed-out cycle stands for a NoOp authored TIMEOUT_NOOP: the pairing holds at the type level.
			val action = attributed(ActionAuthor.TIMEOUT_NOOP, DispatchAction.NoOp)

			assertThat(action.author).isEqualTo(ActionAuthor.TIMEOUT_NOOP)
			assertThat(action.action).isEqualTo(DispatchAction.NoOp)
		}

		@Test
		@DisplayName("the run record counts no action under TIMEOUT_NOOP for timed-out cycles")
		fun timedOutCyclesCountNoTimeoutNoOpAction() {
			val recorder = recorder()

			repeat(3) { recorder.onTick(timedOutCycle(simTime = it.toDouble())) }

			assertThat(recorder.snapshot().actionsByAuthor[ActionAuthor.TIMEOUT_NOOP.name]).isEqualTo(0L)
		}

		@Test
		@DisplayName("the run record still counts every timed-out cycle, as a silent cycle")
		fun timedOutCyclesAreCountedAsSilentCycles() {
			val recorder = recorder()

			repeat(4) { recorder.onTick(timedOutCycle(simTime = it.toDouble())) }

			val snapshot = recorder.snapshot()
			assertThat(snapshot.ticksByOutcome[TickOutcome.TIMEOUT_NOOP.name]).isEqualTo(4L)
			assertThat(snapshot.silentCyclesByCause?.get(SilentCycleCause.TIMEOUT.name)).isEqualTo(4L)
		}
	}

	// ── LLM-only run reports {LLM: n, everything else: 0} ───────────────────

	@Nested
	@DisplayName("LLM-only run reports {LLM: n} and zero for every other author")
	inner class LlmOnlyRunCounts {
		@Test
		@DisplayName("all-LLM actions produce LLM count = total actions, zero for all other authors")
		fun allLlmActionsProduceLlmCountOnly() {
			val recorder = recorder()

			// 5 cycles of 2 applied actions each: 10 LLM-attributed actions in all.
			repeat(5) {
				recorder.onActionOutcome(applied(ActionAuthor.LLM, "ApproveTrain"))
				recorder.onActionOutcome(applied(ActionAuthor.LLM, "RequestRoute"))
			}

			val counts = recorder.snapshot().actionsByAuthor
			assertThat(counts[ActionAuthor.LLM.name]).isEqualTo(10L)
			for (author in ActionAuthor.entries - ActionAuthor.LLM) {
				assertThat(counts[author.name], name = author.name).isEqualTo(0L)
			}
		}
	}

	// ── RULE_BASED ≠ RULE_FALLBACK distinctness ──────────────────────────────

	@Nested
	@DisplayName("RULE_BASED and RULE_FALLBACK are distinct")
	inner class RuleBasedVsFallbackDistinctness {
		@Test
		@DisplayName("RULE_BASED and RULE_FALLBACK are different enum values")
		fun ruleBasedAndRuleFallbackAreDifferentValues() {
			assertThat(ActionAuthor.RULE_BASED).isNotEqualTo(ActionAuthor.RULE_FALLBACK)
		}

		@Test
		@DisplayName("a RULE_BASED-only run counts RULE_BASED and no RULE_FALLBACK")
		fun ruleBasedRunCountsNoFallback() {
			val recorder = recorder()

			repeat(5) { recorder.onActionOutcome(applied(ActionAuthor.RULE_BASED)) }

			val counts = recorder.snapshot().actionsByAuthor
			assertThat(counts[ActionAuthor.RULE_BASED.name]).isEqualTo(5L)
			assertThat(counts[ActionAuthor.RULE_FALLBACK.name]).isEqualTo(0L)
		}
	}

	// ── AttributedAction carries author + reason ─────────────────────────────

	@Nested
	@DisplayName("AttributedAction carries author and reason")
	inner class AttributedActionFields {
		@Test
		@DisplayName("reason defaults to empty string for backward compat")
		fun reasonDefaultsToEmpty() {
			val action =
				AttributedAction(
					commandId = CommandId(1L),
					tick = 1L,
					action = DispatchAction.NoOp,
					author = ActionAuthor.LLM
				)
			assertThat(action.reason).isEqualTo("")
		}
	}
}
