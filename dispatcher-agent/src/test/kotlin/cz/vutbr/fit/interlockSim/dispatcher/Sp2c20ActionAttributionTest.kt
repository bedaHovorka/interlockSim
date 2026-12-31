/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import assertk.assertions.isZero
import ch.qos.logback.classic.Level
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.dispatcher.planner.AuthoredAction
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.TimeoutNoOpCause
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.slf4j.Logger.ROOT_LOGGER_NAME
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit
import ch.qos.logback.classic.Logger as LogbackLogger
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord as CycleRecord

/**
 * Acceptance-criteria tests for SP2c.20 — action-level attribution, rejection codes, C7
 * violation gate (Issue #843).
 *
 * ## Acceptance criteria covered
 *
 * - `c7Clean = false` when [ActionAuthor.RULE_FALLBACK] or [ActionAuthor.SAFETY_NET] action
 *   is observed; the final summary line says so.
 * - [ActionOutcomeSink.onActionOutcome] path produces no log output (sim-thread contract).
 * - [ActionPhase.APPLIED_THEN_FAILED] / [ApplyFailureCode.ALL_PATHS_BLOCKED] is distinct
 *   from [ActionPhase.REJECTED_BY_VALIDATOR] — [ALL_PATHS_BLOCKED] must not count toward the
 *   invalid-output rate.
 * - New types ([ActionPhase], [AuthoredAction], [ActionOutcome], [ActionOutcomeSink]) exist in
 *   the `dispatcher/planner/` package.
 * - [ApplyFailureCode] has all new entries; [ApplyFailureCode.CAP_EXCEEDED_APPLY] replaces the
 *   old `CAP_EXCEEDED` name.
 * - [ActionAuthor.TIMEOUT_NOOP] dispatching action count is always zero (P3-style check).
 *
 * Issue #1617 moved the C7 cases from the removed `DispatcherPreferenceStore` to the run record that holds
 * `c7Clean` now ([DefaultDispatcherRunRecorder], `DispatcherRunSnapshot.c7Clean`, Issue #1476). Dropped with
 * the store: its one-time `C7_VIOLATION` WARN and the `!! C7_VIOLATION !!` prefix of its summary line. No
 * production run ever logged them (the store had no production user); a violation shows as `c7Clean=false`
 * in the recorder's final summary and in the run JSON, and `CleanRunRule` judges every author.
 *
 * @since Issue #843 (SP2c.20 — Goal 10 action attribution + C7 violation gate)
 */
@DisplayName("SP2c.20 — action attribution, rejection codes, C7 violation gate (#843)")
@Timeout(10, unit = TimeUnit.SECONDS)
class Sp2c20ActionAttributionTest {
	// ── Test utilities ──────────────────────────────────────────────────────

	private fun recorder() =
		DefaultDispatcherRunRecorder(
			runId = "sp2c20-test",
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

	private fun applied(author: ActionAuthor) =
		ActionOutcome(
			phase = ActionPhase.APPLIED,
			rejection = null,
			applyFailure = null,
			authored = AuthoredAction(author = author, reason = "", decisionKind = "ApproveTrain", tickIndex = 0L)
		)

	private fun recorderOf(vararg authors: ActionAuthor): DefaultDispatcherRunRecorder =
		recorder().also { recorder -> authors.forEach { recorder.onActionOutcome(applied(it)) } }

	// ── C7 gate: c7Clean flag of the run record ──────────────────────────────

	@Nested
	@DisplayName("c7Clean flag of the run record (SP2c.20)")
	inner class C7Clean {
		@Test
		@DisplayName("c7Clean is true when no actions have been observed")
		fun freshRecordIsC7Clean() {
			assertThat(recorder().snapshot().c7Clean).isTrue()
		}

		@Test
		@DisplayName("c7Clean is true with LLM-only actions")
		fun llmOnlyActionsAreC7Clean() {
			assertThat(recorderOf(ActionAuthor.LLM, ActionAuthor.LLM).snapshot().c7Clean).isTrue()
		}

		@Test
		@DisplayName("c7Clean is true with RULE_BASED actions (intentional rule-based run, not a violation)")
		fun ruleBasedActionsAreC7Clean() {
			assertThat(recorderOf(ActionAuthor.RULE_BASED).snapshot().c7Clean).isTrue()
		}

		@Test
		@DisplayName("c7Clean is true with TIMEOUT_NOOP cycles (safe no-op, not a violation)")
		fun timeoutNoopIsC7Clean() {
			val recorder = recorder()
			recorder.onTick(
				CycleRecord(TickOutcome.TIMEOUT_NOOP, simTime = 1.0, timeoutNoOpCause = TimeoutNoOpCause.DEADLINE_MISS)
			)
			assertThat(recorder.snapshot().c7Clean).isTrue()
		}

		@Test
		@DisplayName("c7Clean is false even if only one of many actions is a RULE_FALLBACK action")
		fun singleRuleFallbackActionSetsC7CleanFalseForRun() {
			val recorder = recorderOf(ActionAuthor.LLM, ActionAuthor.RULE_FALLBACK, ActionAuthor.LLM)
			assertThat(recorder.finish(RunEndCause.NATURAL_COMPLETION).c7Clean).isFalse()
		}
	}

	// ── C7 gate: the final summary line ──────────────────────────────────────

	@Nested
	@DisplayName("final summary carries c7Clean (SP2c.20)")
	inner class SummaryC7Field {
		private lateinit var rootLogger: LogbackLogger
		private lateinit var dispatcherLogger: LogbackLogger
		private lateinit var appender: ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
		private var originalRootLevel: Level = Level.WARN
		private var originalDispatcherLevel: Level = Level.WARN

		@BeforeEach
		fun attachAppender() {
			rootLogger = LoggerFactory.getLogger(ROOT_LOGGER_NAME) as LogbackLogger
			dispatcherLogger =
				LoggerFactory.getLogger("cz.vutbr.fit.interlockSim.dispatcher") as LogbackLogger
			originalRootLevel = rootLogger.level
			originalDispatcherLevel = dispatcherLogger.level
			rootLogger.level = Level.INFO
			dispatcherLogger.level = Level.INFO
			appender = ListAppender()
			rootLogger.addAppender(appender)
			appender.start()
		}

		@AfterEach
		fun detachAppender() {
			rootLogger.detachAppender(appender)
			rootLogger.level = originalRootLevel
			dispatcherLogger.level = originalDispatcherLevel
		}

		private fun finalSummary(): String =
			appender.list
				.map { it.formattedMessage }
				.single { it.contains("[DispatcherRunRecorder] final summary") }

		@Test
		@DisplayName("summary says c7Clean=true for an LLM-only run")
		fun summaryIsCleanForLlmOnlyRun() {
			recorderOf(ActionAuthor.LLM).logFinalSummary()

			assertThat(finalSummary()).contains("c7Clean=true")
		}

		@Test
		@DisplayName("summary says c7Clean=false when a RULE_FALLBACK action was counted")
		fun summaryIsNotCleanWhenRuleFallback() {
			recorderOf(ActionAuthor.RULE_FALLBACK).logFinalSummary()

			assertThat(finalSummary()).contains("c7Clean=false")
		}

		@Test
		@DisplayName("summary says c7Clean=false when a SAFETY_NET action was counted")
		fun summaryIsNotCleanWhenSafetyNet() {
			recorderOf(ActionAuthor.SAFETY_NET).logFinalSummary()

			assertThat(finalSummary()).contains("c7Clean=false")
		}
	}

	// ── ActionOutcomeSink: no-logging contract ───────────────────────────────

	@Nested
	@DisplayName("ActionOutcomeSink no-logging contract (SP2c.20)")
	inner class ActionOutcomeSinkNoLogging {
		private lateinit var rootLogger: LogbackLogger
		private lateinit var appender: ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
		private var originalRootLevel: Level = Level.WARN

		@BeforeEach
		fun attachAppender() {
			rootLogger = LoggerFactory.getLogger(ROOT_LOGGER_NAME) as LogbackLogger
			originalRootLevel = rootLogger.level
			rootLogger.level = Level.TRACE
			appender = ListAppender()
			rootLogger.addAppender(appender)
			appender.start()
		}

		@AfterEach
		fun detachAppender() {
			rootLogger.detachAppender(appender)
			rootLogger.level = originalRootLevel
		}

		@Test
		@DisplayName("ActionOutcomeSink.onActionOutcome is called by the applier without producing log output")
		fun actionOutcomeSinkProducesNoLogOutput() {
			// Record all outcomes, then check no logs were produced DURING onActionOutcome
			val outcomes = mutableListOf<ActionOutcome>()
			val logCountsAtCallTime = mutableListOf<Int>()
			val sink =
				ActionOutcomeSink { outcome ->
					// Capture log count at the moment of the call — a logging sink would increase it
					logCountsAtCallTime.add(appender.list.size)
					outcomes.add(outcome)
					// Deliberately no logging here — this is the correct contract
				}

			val queue = DirectDecisionHandOff()
			val networkActuator = mockk<NetworkActuatorPort>(relaxed = true)
			val applier =
				DispatchDecisionApplier(
					queue = queue,
					networkActuator = networkActuator,
					onApproveTrain = admitting(),
					actionOutcomeSink = sink,
					routeTable = RouteTable.EMPTY
				)

			// Clear any log events from setup
			appender.list.clear()

			queue.postAll(listOf(HighLevelCommand.ApproveTrain("T-1")), ActionAuthor.LLM)
			applier.onControlStep()

			// The sink was called exactly once (one ApproveTrain decision)
			assertThat(outcomes).hasSize(1)
			assertThat(outcomes.first().authored).isNotNull()

			// No new log entries were produced by the applier DURING the onActionOutcome callback
			// (the count at call time was 0 since we cleared before posting)
			assertThat(logCountsAtCallTime).hasSize(1)
			assertThat(logCountsAtCallTime.first()).isZero()
		}

		@Test
		@DisplayName("onActionOutcome is NOT called for NoAction decisions")
		fun noActionDecisionsDoNotTriggerSink() {
			val outcomes = mutableListOf<ActionOutcome>()
			val sink = ActionOutcomeSink { outcome -> outcomes.add(outcome) }

			val queue = DirectDecisionHandOff()
			val networkActuator = mockk<NetworkActuatorPort>(relaxed = true)
			val applier =
				DispatchDecisionApplier(
					queue = queue,
					networkActuator = networkActuator,
					onApproveTrain = admitting(),
					actionOutcomeSink = sink,
					routeTable = RouteTable.EMPTY
				)

			queue.postAll(listOf(HighLevelCommand.NoOp()), ActionAuthor.LLM)
			applier.onControlStep()

			assertThat(outcomes).hasSize(0)
		}

		@Test
		@DisplayName("ActionOutcomeSink is not called when null (backward-compat: no-op when not wired)")
		fun nullSinkIsNoOp() {
			// No assertion needed — just verify no NPE is thrown when sink is null (default)
			val queue = DirectDecisionHandOff()
			val applier =
				DispatchDecisionApplier(
					queue = queue,
					networkActuator = mockk(relaxed = true),
					onApproveTrain = admitting(),
					// actionOutcomeSink = null (default)
					routeTable = RouteTable.EMPTY
				)

			queue.postAll(listOf(HighLevelCommand.ApproveTrain("T-1")), ActionAuthor.LLM)
			applier.onControlStep() // must not throw
		}

		@Test
		@DisplayName(
			"tickIndex is -1 when the correlation map has no entry for the drained decision " +
				"(SP2c.20 follow-up, AC #4 end-to-end)"
		)
		fun tickIndexIsMinusOneWhenUnattributed() {
			val outcomes = mutableListOf<ActionOutcome>()
			val sink = ActionOutcomeSink { outcome -> outcomes.add(outcome) }
			val correlationMap = CommandCorrelationMap()
			// The queue is NOT wired with correlationMap, so postAll below never registers this
			// decision — simulating a decision that reaches the applier without a correlation
			// entry (e.g. posted without going through the registration path).
			val queue = DirectDecisionHandOff()
			val applier =
				DispatchDecisionApplier(
					queue = queue,
					networkActuator = mockk(relaxed = true),
					onApproveTrain = admitting(),
					correlationMap = correlationMap,
					actionOutcomeSink = sink,
					routeTable = RouteTable.EMPTY
				)

			queue.postAll(listOf(HighLevelCommand.ApproveTrain("T-1")), ActionAuthor.LLM)
			applier.onControlStep()

			assertThat(outcomes).hasSize(1)
			assertThat(outcomes.first().authored.tickIndex).isEqualTo(-1L)
			assertThat(correlationMap.unattributedApplies).isGreaterThanOrEqualTo(1L)
		}

		@Test
		@DisplayName(
			"DROPPED_INVALID branch: the onActionOutcome sink call itself produces no log output " +
				"(the preceding logger.warn is expected and allowed)"
		)
		fun droppedInvalidSinkCallProducesNoLogOutput() {
			val outcomes = mutableListOf<ActionOutcome>()
			val logCountsAtCallTime = mutableListOf<Int>()
			val sink =
				ActionOutcomeSink { outcome ->
					logCountsAtCallTime.add(appender.list.size)
					outcomes.add(outcome)
				}
			val networkActuator = mockk<NetworkActuatorPort>(relaxed = true)
			every { networkActuator.requestRoute(any(), any(), any()) } throws
				IllegalArgumentException("bad request argument")
			val queue = DirectDecisionHandOff()
			val applier =
				DispatchDecisionApplier(
					queue = queue,
					networkActuator = networkActuator,
					onApproveTrain = admitting(),
					actionOutcomeSink = sink,
					routeTable = RouteTable.EMPTY
				)

			queue.postAll(listOf(HighLevelCommand.RequestRoute("T1", "zA", "doA1")), ActionAuthor.LLM)
			applier.onControlStep()

			assertThat(outcomes).hasSize(1)
			assertThat(outcomes.first().applyFailure).isEqualTo(ApplyFailureCode.DROPPED_INVALID)
			// The applier's own logger.warn(e) fires BEFORE the sink call, so appender.list is
			// non-empty by then — the invariant under test is that the sink call itself adds
			// nothing on top: the log count at call time must equal the final log count.
			assertThat(logCountsAtCallTime).hasSize(1)
			assertThat(logCountsAtCallTime.first()).isEqualTo(appender.list.size)
		}
	}

	// ── ALL_PATHS_BLOCKED vs invalid-output rate ─────────────────────────────

	@Nested
	@DisplayName("ALL_PATHS_BLOCKED excluded from invalid-output rate (SP2c.20)")
	inner class AllPathsBlockedNotInvalidOutput {
		@Test
		@DisplayName("APPLIED_THEN_FAILED / ALL_PATHS_BLOCKED is distinct from REJECTED_BY_VALIDATOR")
		fun appliedThenFailedIsDistinctFromRejectedByValidator() {
			val blockedOutcome =
				ActionOutcome(
					phase = ActionPhase.APPLIED_THEN_FAILED,
					rejection = null,
					applyFailure = ApplyFailureCode.ALL_PATHS_BLOCKED,
					authored = AuthoredAction(ActionAuthor.LLM, "route attempt", "RequestRoute", 1L)
				)
			val rejectedOutcome =
				ActionOutcome(
					phase = ActionPhase.REJECTED_BY_VALIDATOR,
					rejection = RejectionCode.UNKNOWN_ENDPOINT,
					applyFailure = null,
					authored = AuthoredAction(ActionAuthor.LLM, "", "RequestRoute", 1L)
				)

			// APPLIED_THEN_FAILED is not REJECTED_BY_VALIDATOR
			assertThat(blockedOutcome.phase).isNotEqualTo(rejectedOutcome.phase)
			// ALL_PATHS_BLOCKED has no rejection code
			assertThat(blockedOutcome.rejection).isNull()
			// REJECTED_BY_VALIDATOR has no apply-failure code
			assertThat(rejectedOutcome.applyFailure).isNull()
		}

		@Test
		@DisplayName("ALL_PATHS_BLOCKED ActionOutcome is valid (invariants hold)")
		fun allPathsBlockedOutcomeIsValid() {
			val outcome =
				ActionOutcome(
					phase = ActionPhase.APPLIED_THEN_FAILED,
					rejection = null,
					applyFailure = ApplyFailureCode.ALL_PATHS_BLOCKED,
					authored = AuthoredAction(ActionAuthor.LLM, "no free path", "RequestRoute", 1L)
				)
			assertThat(outcome.phase).isNotEqualTo(ActionPhase.REJECTED_BY_VALIDATOR)
			assertThat(outcome.applyFailure).isNotNull()
		}
	}

	// ── New ApplyFailureCode entries ─────────────────────────────────────────

	@Nested
	@DisplayName("ApplyFailureCode expanded entries (SP2c.20)")
	inner class ApplyFailureCodeEntries {
		@Test
		@DisplayName("ApplyFailureCode has all required SP2c.20 entries")
		fun applyFailureCodeHasAllRequiredEntries() {
			val names = ApplyFailureCode.entries.map { it.name }.toSet()
			assertThat(names.contains("ALL_PATHS_BLOCKED")).isTrue()
			assertThat(names.contains("CONFLICT")).isTrue()
			assertThat(names.contains("NO_ROUTE_EXISTS")).isTrue()
			assertThat(names.contains("APPROVE_REJECTED")).isTrue()
			assertThat(names.contains("CAP_EXCEEDED_APPLY")).isTrue()
			assertThat(names.contains("DROPPED_INVALID")).isTrue()
		}

		@Test
		@DisplayName("ApplyFailureCode does NOT have the old CAP_EXCEEDED name (renamed to CAP_EXCEEDED_APPLY)")
		fun capExceededWasRenamed() {
			val names = ApplyFailureCode.entries.map { it.name }.toSet()
			assertThat(names.contains("CAP_EXCEEDED")).isFalse()
			assertThat(names.contains("CAP_EXCEEDED_APPLY")).isTrue()
		}

		/**
		 * `ORIGIN_NOT_CONTIGUOUS` is the one deliberate addition since SP2c.20 (Issue #893,
		 * task A-R1): a route origin that is not contiguous with the train's own footprint is
		 * an LLM-output error and must be counted apart from `ALL_PATHS_BLOCKED` contention.
		 * The guard itself stands — every further entry still has to be argued for here. Issue #1464 deleted
		 * `CONDITION_FAILED` (#1463 Q2); typed decoders skip that name in older run JSONs.
		 */
		@Test
		@DisplayName("ApplyFailureCode has exactly the expected entries — no stray additions")
		fun applyFailureCodeIsExactlyTheExpectedSet() {
			val names = ApplyFailureCode.entries.map { it.name }.toSet()
			assertThat(names).isEqualTo(
				setOf(
					"ALL_PATHS_BLOCKED",
					"CONFLICT",
					"NO_ROUTE_EXISTS",
					"APPROVE_REJECTED",
					"CAP_EXCEEDED_APPLY",
					"ORIGIN_NOT_CONTIGUOUS",
					"DROPPED_INVALID",
					// Issue #903: permanent geometric impossibility (rear-facing START or
					// unconfigurable switch), excluded from ALL_PATHS_BLOCKED's contention bucket.
					"GEOMETRICALLY_IMPOSSIBLE",
					// Issue #1066: candidate does not continue the route the train already holds;
					// not contention, so excluded from ALL_PATHS_BLOCKED.
					"DIVERGES_FROM_HELD_ROUTE",
					// Issue #973: a refusal that never reached pathfinding (unknown endpoint), split
					// out of NO_ROUTE_EXISTS so that code means only "no switch-legal route".
					"UNRESOLVED_ENDPOINT"
				)
			)
		}
	}

	// ── New planner types in correct package ─────────────────────────────────

	@Nested
	@DisplayName("New SP2c.20 types exist in dispatcher/planner/ package")
	inner class PlannerPackageTypes {
		@Test
		@DisplayName("ActionPhase is in the planner package with the required enum values")
		fun actionPhaseIsInPlannerPackage() {
			val pkg = cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase::class.java.packageName
			assertThat(pkg).contains("dispatcher.planner")
			val names =
				cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase.entries
					.map { it.name }
					.toSet()
			assertThat(names.contains("EMITTED")).isTrue()
			assertThat(names.contains("REJECTED_BY_VALIDATOR")).isTrue()
			assertThat(names.contains("APPLIED")).isTrue()
			assertThat(names.contains("APPLIED_THEN_FAILED")).isTrue()
		}

		@Test
		@DisplayName("AuthoredAction is in the planner package")
		fun authoredActionIsInPlannerPackage() {
			val pkg = cz.vutbr.fit.interlockSim.dispatcher.planner.AuthoredAction::class.java.packageName
			assertThat(pkg).contains("dispatcher.planner")
		}

		@Test
		@DisplayName("ActionOutcome is in the planner package")
		fun actionOutcomeIsInPlannerPackage() {
			val pkg = cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome::class.java.packageName
			assertThat(pkg).contains("dispatcher.planner")
		}

		@Test
		@DisplayName("ActionOutcomeSink is in the planner package")
		fun actionOutcomeSinkIsInPlannerPackage() {
			val pkg = cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink::class.java.packageName
			assertThat(pkg).contains("dispatcher.planner")
		}
	}

	// ── TIMEOUT_NOOP dispatching-action count is always zero ────────────────

	@Nested
	@DisplayName("TIMEOUT_NOOP dispatching actions count (P3-style check)")
	inner class TimeoutNoopDispatchingCount {
		@Test
		@DisplayName(
			"P3 (SP2c.20 follow-up): an all-timeout run counts zero actions for every author, " +
				"not just TIMEOUT_NOOP — the admission safety net is deleted (SP2c.8), so there is no " +
				"author left that could originate a dispatching action outside LLM/RULE_BASED intent"
		)
		fun allTimeoutRunHasZeroActionsForEveryAuthor() {
			val recorder = recorder()
			repeat(5) { i ->
				recorder.onTick(
					CycleRecord(
						TickOutcome.TIMEOUT_NOOP,
						simTime = i.toDouble(),
						timeoutNoOpCause = TimeoutNoOpCause.DEADLINE_MISS
					)
				)
			}

			val counts = recorder.snapshot().actionsByAuthor
			ActionAuthor.entries.forEach { author ->
				assertThat(counts[author.name], name = author.name).isEqualTo(0L)
			}
		}
	}

	// ── unattributedApplies counter ──────────────────────────────────────────

	@Nested
	@DisplayName("CommandCorrelationMap.unattributedApplies counter (SP2c.20)")
	inner class UnattributedApplies {
		@Test
		@DisplayName("unattributedApplies is zero when all decisions are registered")
		fun unattributedIsZeroWhenAllRegistered() {
			val map = CommandCorrelationMap()
			map.newCycle()
			val decisions = listOf(HighLevelCommand.ApproveTrain("T-1"))
			map.register(decisions, ActionAuthor.LLM)
			map.correlate(decisions[0]) // evict
			assertThat(map.unattributedApplies).isZero()
		}

		@Test
		@DisplayName("unattributedApplies increments when a decision is correlated without a registered entry")
		fun unattributedIncrementsOnMissingEntry() {
			val map = CommandCorrelationMap()
			// Correlate a decision that was never registered
			val decision = HighLevelCommand.ApproveTrain("T-orphan")
			map.correlate(decision)
			assertThat(map.unattributedApplies).isGreaterThanOrEqualTo(1L)
		}

		@Test
		@DisplayName("CommandAndTick carries author and reason from register call")
		fun commandAndTickCarriesAuthorAndReason() {
			val map = CommandCorrelationMap()
			map.newCycle()
			val decision = HighLevelCommand.ApproveTrain("T-1")
			map.register(listOf(decision), ActionAuthor.RULE_FALLBACK, "test reason")
			val entry = map.correlate(decision)
			assertThat(entry).isNotNull()
			assertThat(entry!!.author).isEqualTo(ActionAuthor.RULE_FALLBACK)
			assertThat(entry.reason).isEqualTo("test reason")
		}
	}
}
