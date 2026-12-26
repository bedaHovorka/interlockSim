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
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.ApplyFailureCode
import cz.vutbr.fit.interlockSim.dispatcher.OperatorRejection
import cz.vutbr.fit.interlockSim.dispatcher.OperatorRejectionSink
import cz.vutbr.fit.interlockSim.dispatcher.RejectionCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.nio.file.Path

/**
 * The clean-run rule of Goal 9B (Issue #1476, rulings Q1 and Q2 of #1475): a run is clean when its end
 * cause is natural completion, its run JSON has the #1476 schema or later, every author other than `LLM`
 * and `TIMEOUT_NOOP` has zero actions, and the unattributed-action count is zero.
 *
 * Every case drives a real [DefaultDispatcherRunRecorder] and judges its frozen snapshot, so the test pins
 * the counters the recorder writes together with the rule that reads them. One case per counted row of
 * #1475 (C1-C6 and C13-C14 through [CountedAutomatic], C8-C12 and C15 through the action author).
 */
@DisplayName("The clean-run rule judges a run by its run JSON (Issue #1476)")
class CleanRunRuleTest {
	private val params =
		RunParameters(
			tickPeriodMs = 0L,
			historyN = 0,
			temperature = 0.28,
			maxActionsPerTick = 3,
			model = MODEL,
			seed = null
		)

	private fun recorder(arm: DispatcherArm = DispatcherArm.LLM_TOOL_CALLING) =
		DefaultDispatcherRunRecorder(runId = "clean-run", arm = arm, params = params)

	private fun outcome(
		author: ActionAuthor,
		tickIndex: Long = 0L
	): ActionOutcome =
		ActionOutcome(
			phase = ActionPhase.APPLIED,
			rejection = null,
			applyFailure = null,
			authored =
				AuthoredAction(author = author, reason = "test", decisionKind = "RequestRoute", tickIndex = tickIndex)
		)

	/** A recorder that saw [llmActions] applied LLM actions in as many acting cycles. */
	private fun llmRun(llmActions: Int = 3): DefaultDispatcherRunRecorder =
		recorder().apply {
			repeat(llmActions) { index ->
				onTick(TickRecord(TickOutcome.LLM_ACTIONS, simTime = index.toDouble()))
				onActionOutcome(outcome(ActionAuthor.LLM, tickIndex = index.toLong()))
			}
		}

	@Test
	fun `a run with only LLM actions that completed naturally is clean`() {
		val snapshot = llmRun().finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(CleanRunRule.violations(snapshot)).isEmpty()
		assertThat(CleanRunRule.isClean(snapshot)).isTrue()
		assertThat(snapshot.schemaVersion).isEqualTo(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION)
		assertThat(snapshot.commandSource).isEqualTo(CommandSource(CommandSourceKind.LLM, MODEL))
	}

	@ParameterizedTest(name = "{0} counts under its author and breaks a clean run")
	@EnumSource(CountedAutomatic::class)
	fun `each counted automatic without an action path raises its author's counter and the run is not clean`(
		automatic: CountedAutomatic
	) {
		val recorder = llmRun()
		recorder.onCountedAutomatics(mapOf(automatic to 1L))
		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.countedAutomatics?.get(automatic.name), name = "row counter").isEqualTo(1L)
		assertThat(snapshot.actionsByAuthor[automatic.author.name], name = "author counter").isEqualTo(1L)
		assertThat(snapshot.actionsByAuthor[ActionAuthor.LLM.name], name = "LLM counter").isEqualTo(3L)
		assertThat(CleanRunRule.isClean(snapshot)).isFalse()
		assertThat(CleanRunRule.violations(snapshot)).contains(CleanRunRule.Violation.COUNTED_AUTHOR_ACTED)
	}

	@Test
	fun `the rows map to the authors the 1475 table names`() {
		assertThat(CountedAutomatic.EXPIRY_WHOLE_HOLDING.author).isEqualTo(ActionAuthor.EXPIRY)
		assertThat(CountedAutomatic.EXPIRY_OCCUPYING_TAIL.author).isEqualTo(ActionAuthor.EXPIRY)
		assertThat(CountedAutomatic.EXPIRY_ON_REQUEST.author).isEqualTo(ActionAuthor.EXPIRY)
		assertThat(CountedAutomatic.SWEEP_STALE.author).isEqualTo(ActionAuthor.ORPHAN_SWEEP)
		assertThat(CountedAutomatic.SWEEP_PARTIAL.author).isEqualTo(ActionAuthor.ORPHAN_SWEEP)
		assertThat(CountedAutomatic.SWEEP_PHANTOM.author).isEqualTo(ActionAuthor.ORPHAN_SWEEP)
		assertThat(CountedAutomatic.EMERGENCY_RESTRICTION.author).isEqualTo(ActionAuthor.EMERGENCY_SYSTEM)
		assertThat(CountedAutomatic.WATCHDOG_STOP.author).isEqualTo(ActionAuthor.WATCHDOG)
	}

	@ParameterizedTest(name = "{0}: an action by {1} counts under it and breaks a clean run")
	@CsvSource(
		"C8 rule fallback, RULE_FALLBACK",
		"C9 admission safety net, SAFETY_NET",
		"C10 interlocking target choice, SAFETY_NET",
		"C11 entry target choice, SAFETY_NET",
		"C12 SEMI_AUTO approval, OPERATOR",
		"C15 rule-based control arm, RULE_BASED"
	)
	fun `each counted row with an action path raises its author's counter and the run is not clean`(
		row: String,
		author: ActionAuthor
	) {
		val recorder = llmRun()
		recorder.onActionOutcome(outcome(author))
		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.actionsByAuthor[author.name], name = "$row author counter").isEqualTo(1L)
		// Counted once, under its own author, and not also under LLM (C10/C11 rule of #1475).
		assertThat(snapshot.actionsByAuthor[ActionAuthor.LLM.name], name = "$row LLM counter").isEqualTo(3L)
		assertThat(CleanRunRule.isClean(snapshot), name = row).isFalse()
	}

	@Test
	fun `a refused RULE_FALLBACK request still breaks a clean run`() {
		// C8 counts the actions a rule policy originates (#1475 §1b.2), applied or refused; the
		// once-per-state-change rule of §1b.1 is the automatics' rule only.
		val recorder = llmRun()
		recorder.onActionOutcome(
			ActionOutcome(
				phase = ActionPhase.APPLIED_THEN_FAILED,
				rejection = null,
				applyFailure = ApplyFailureCode.ALL_PATHS_BLOCKED,
				authored = AuthoredAction(ActionAuthor.RULE_FALLBACK, "fallback", "RequestRoute", tickIndex = 7L)
			)
		)
		recorder.onActionOutcome(
			ActionOutcome(
				phase = ActionPhase.REJECTED_BY_VALIDATOR,
				rejection = RejectionCode.entries.first(),
				applyFailure = null,
				authored = AuthoredAction(ActionAuthor.RULE_FALLBACK, "fallback", "RequestRoute", tickIndex = 8L)
			)
		)
		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.actionsByAuthor[ActionAuthor.RULE_FALLBACK.name]).isEqualTo(2L)
		assertThat(snapshot.c7Clean).isFalse()
		assertThat(CleanRunRule.violations(snapshot)).containsExactly(CleanRunRule.Violation.COUNTED_AUTHOR_ACTED)
	}

	@Test
	fun `a run whose silent cycles are timeouts, no_op cycles and empty answers besides LLM actions is clean`() {
		val recorder = llmRun()
		recorder.onTick(TickRecord(TickOutcome.TIMEOUT_NOOP, 10.0, timeoutNoOpCause = TimeoutNoOpCause.DEADLINE_MISS))
		recorder.onTick(TickRecord(TickOutcome.TIMEOUT_NOOP, 11.0, timeoutNoOpCause = TimeoutNoOpCause.DEADLINE_MISS))
		recorder.onTick(
			TickRecord(TickOutcome.TIMEOUT_NOOP, 12.0, timeoutNoOpCause = TimeoutNoOpCause.EMPTY_UNPARSEABLE)
		)
		recorder.onTick(TickRecord(TickOutcome.TIMEOUT_NOOP, 12.5, timeoutNoOpCause = TimeoutNoOpCause.NO_TOOL_CALL))
		recorder.onTick(TickRecord(TickOutcome.LLM_SILENT_ALL_MOVING, 13.0))
		repeat(3) { recorder.onTick(TickRecord(TickOutcome.LLM_NO_OP, 14.0 + it)) }
		// The deadline substitute itself is a TIMEOUT_NOOP-authored no-op: allowed by the rule.
		recorder.onActionOutcome(outcome(ActionAuthor.TIMEOUT_NOOP))
		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(CleanRunRule.violations(snapshot)).isEmpty()
		assertThat(snapshot.silentCyclesByCause).isEqualTo(
			causes(
				SilentCycleCause.TIMEOUT to 2L,
				SilentCycleCause.NO_OP to 3L,
				SilentCycleCause.NO_TOOL_CALL to 2L,
				SilentCycleCause.PARSE_ERROR to 1L
			)
		)
	}

	@Test
	fun `a cycle cut by the num_predict cap counts under THINKING_TRUNCATED only, never also as a timeout`() {
		// THINKING_TRUNCATED is the #1342 sub-cause of TIMEOUT_NOOP; the map is read by name, so it is
		// counted as soon as #1342 adds the cause.
		val counts =
			SilentCycleCause.countsFrom(
				ticksByOutcome = mapOf(TickOutcome.TIMEOUT_NOOP.name to 3L),
				timeoutNoOpByCause =
					mapOf(
						TimeoutNoOpCause.DEADLINE_MISS.name to 1L,
						SilentCycleCause.THINKING_TRUNCATED.name to 2L
					)
			)

		assertThat(counts[SilentCycleCause.THINKING_TRUNCATED.name]).isEqualTo(2L)
		assertThat(counts[SilentCycleCause.TIMEOUT.name]).isEqualTo(1L)
		assertThat(counts.values.sum()).isEqualTo(3L)
	}

	@Test
	fun `a cut cycle that already emitted counts its actions under LLM`() {
		// A cycle the num_predict cap cut after it emitted commands is an acting cycle, not a silent one
		// (#1475 §1b.1): its tick is LLM_ACTIONS and its commands are LLM actions. The MockWebServer
		// done_reason=length variant comes with the chain rebase onto #1342.
		val recorder = llmRun()
		recorder.onTick(TickRecord(TickOutcome.LLM_ACTIONS, simTime = 20.0))
		recorder.onActionOutcome(outcome(ActionAuthor.LLM, tickIndex = 20L))
		recorder.onActionOutcome(outcome(ActionAuthor.LLM, tickIndex = 20L))
		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.actionsByAuthor[ActionAuthor.LLM.name]).isEqualTo(5L)
		assertThat(snapshot.silentCyclesByCause?.values?.sum()).isEqualTo(0L)
		assertThat(CleanRunRule.isClean(snapshot)).isTrue()
	}

	@Test
	fun `a run whose only acting cycle is TIMEOUT_WITH_EMERGENCY is clean and that cycle is not silent`() {
		// Issue #1484 (TSE ruling on TIMEOUT_WITH_EMERGENCY): the timed-out cycle posted an emergency command, its act,
		// counted under LLM; it is never TIMEOUT_NOOP with DEADLINE_MISS and never a SilentCycleCause.
		val recorder = llmRun()
		recorder.onTick(TickRecord(TickOutcome.TIMEOUT_WITH_EMERGENCY, simTime = 20.0))
		recorder.onActionOutcome(outcome(ActionAuthor.LLM, tickIndex = 20L))
		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.ticksByOutcome[TickOutcome.TIMEOUT_WITH_EMERGENCY.name]).isEqualTo(1L)
		assertThat(snapshot.silentCyclesByCause?.values?.sum()).isEqualTo(0L)
		assertThat(SilentCycleCause.entries.map { it.name }.contains(TickOutcome.TIMEOUT_WITH_EMERGENCY.name)).isFalse()
		assertThat(CleanRunRule.isClean(snapshot)).isTrue()
	}

	@Test
	fun `a snapshot of the clean-run schema without a command source is not clean`() {
		val snapshot = llmRun().finish(RunEndCause.NATURAL_COMPLETION).copy(commandSource = null)

		assertThat(CleanRunRule.violations(snapshot)).containsExactly(CleanRunRule.Violation.NO_COMMAND_SOURCE)
	}

	@Test
	fun `a non-zero unattributed-action count makes the run not clean`() {
		val recorder = llmRun()
		recorder.onActionOutcome(outcome(ActionAuthor.LLM, tickIndex = -1L))
		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.unattributedApplies).isEqualTo(1L)
		// Issue #1477: the unattributed action is not credited to LLM (llmRun's three actions only).
		assertThat(snapshot.actionsByAuthor[ActionAuthor.LLM.name]).isEqualTo(3L)
		assertThat(CleanRunRule.violations(snapshot)).containsExactly(CleanRunRule.Violation.UNATTRIBUTED_ACTIONS)
	}

	@Test
	fun `a clean-run snapshot with an empty countedAutomatics map is not clean`() {
		val snapshot = llmRun().finish(RunEndCause.NATURAL_COMPLETION).copy(countedAutomatics = emptyMap())

		assertThat(CleanRunRule.violations(snapshot)).containsExactly(CleanRunRule.Violation.INCOMPLETE_COUNTERS)
	}

	@ParameterizedTest(name = "a snapshot without the {0} row is not clean")
	@EnumSource(CountedAutomatic::class)
	fun `a clean-run snapshot missing one counted-automatic key is not clean`(automatic: CountedAutomatic) {
		val complete = llmRun().finish(RunEndCause.NATURAL_COMPLETION)
		val snapshot = complete.copy(countedAutomatics = complete.countedAutomatics?.minus(automatic.name))

		assertThat(CleanRunRule.violations(snapshot)).containsExactly(CleanRunRule.Violation.INCOMPLETE_COUNTERS)
	}

	@ParameterizedTest(name = "a snapshot without the {0} author is not clean")
	@EnumSource(ActionAuthor::class)
	fun `a clean-run snapshot missing one author key is not clean`(author: ActionAuthor) {
		val complete = llmRun().finish(RunEndCause.NATURAL_COMPLETION)
		val snapshot = complete.copy(actionsByAuthor = complete.actionsByAuthor - author.name)

		assertThat(CleanRunRule.violations(snapshot)).contains(CleanRunRule.Violation.INCOMPLETE_COUNTERS)
	}

	@Test
	fun `a clean-run snapshot without silentCyclesByCause is not clean`() {
		val complete = llmRun().finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(CleanRunRule.violations(complete.copy(silentCyclesByCause = null)))
			.containsExactly(CleanRunRule.Violation.INCOMPLETE_COUNTERS)
		assertThat(
			CleanRunRule.violations(
				complete.copy(silentCyclesByCause = complete.silentCyclesByCause?.minus(SilentCycleCause.NO_OP.name))
			)
		).containsExactly(CleanRunRule.Violation.INCOMPLETE_COUNTERS)
	}

	@Test
	fun `an author total below the sum of its counted rows is not clean`() {
		val complete = llmRun().finish(RunEndCause.NATURAL_COMPLETION)
		// The row says the expiry acted twice, the one map the rule reads says it never did.
		val snapshot =
			complete.copy(
				countedAutomatics = complete.countedAutomatics?.plus(CountedAutomatic.EXPIRY_WHOLE_HOLDING.name to 2L)
			)

		assertThat(snapshot.actionsByAuthor[ActionAuthor.EXPIRY.name]).isEqualTo(0L)
		assertThat(CleanRunRule.violations(snapshot)).containsExactly(CleanRunRule.Violation.INCOMPLETE_COUNTERS)
	}

	@Test
	fun `the keys a schema-17 file must carry stay pinned to schema 17`() {
		assertThat(CleanRunRule.requiredCountedAutomaticKeys(SCHEMA_OF_1476))
			.isEqualTo(CountedAutomatic.entries.map { it.name }.toSet())
		assertThat(CleanRunRule.requiredAuthorKeys(SCHEMA_OF_1476))
			.isEqualTo(ActionAuthor.entries.map { it.name }.toSet())
		assertThat(CleanRunRule.requiredCountedAutomaticKeys(SCHEMA_BEFORE_1476)).isEmpty()
		assertThat(CleanRunRule.requiredAuthorKeys(SCHEMA_BEFORE_1476)).isEmpty()
	}

	@Test
	fun `exception and open-breaker cycles are silent and count under their own causes`() {
		// Issue #1413 (O3 ruling A): after the fallback is gone an LLM exception and an open-breaker skip are silent
		// cycles, each under its own cause, so a run JSON tells a failed model from a held-back one.
		val recorder = llmRun()
		recorder.onTick(TickRecord(TickOutcome.LLM_EXCEPTION, 10.0))
		recorder.onTick(TickRecord(TickOutcome.LLM_EXCEPTION, 11.0))
		recorder.onTick(TickRecord(TickOutcome.TIMEOUT_NOOP, 12.0, timeoutNoOpCause = TimeoutNoOpCause.CIRCUIT_OPEN))
		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.silentCyclesByCause).isEqualTo(
			causes(SilentCycleCause.EXCEPTION to 2L, SilentCycleCause.BREAKER_OPEN to 1L)
		)
		assertThat(CleanRunRule.violations(snapshot)).isEmpty()
	}

	@Test
	fun `a schema-40 file without the two causes of 1413 can still be judged`() {
		val complete = llmRun().finish(RunEndCause.NATURAL_COMPLETION)
		val schema28 = complete.asLegacyFile(SCHEMA_BEFORE_1413)

		assertThat(schema28.silentCyclesByCause?.keys)
			.isEqualTo(setOf("TIMEOUT", "THINKING_TRUNCATED", "EMPTY_PLAN", "NO_OP"))

		assertThat(CleanRunRule.violations(schema28)).isEmpty()
	}

	@ParameterizedTest(name = "a schema-41 file without {0} is incomplete")
	@EnumSource(SilentCycleCause::class, names = ["EXCEPTION", "BREAKER_OPEN"])
	fun `a schema-41 file without a cause of 1413 is incomplete`(cause: SilentCycleCause) {
		val complete = llmRun().finish(RunEndCause.NATURAL_COMPLETION)
		val schema29 = complete.asLegacyFile(SCHEMA_OF_1413)
		val snapshot = schema29.copy(silentCyclesByCause = schema29.silentCyclesByCause?.minus(cause.name))

		assertThat(CleanRunRule.violations(schema29)).isEmpty()
		assertThat(CleanRunRule.violations(snapshot)).containsExactly(CleanRunRule.Violation.INCOMPLETE_COUNTERS)
	}

	@Test
	fun `a schema-41 file without the SP11 causes and with EMPTY_PLAN can still be judged`() {
		// Issue #1635: a file of the schema before the split carries EMPTY_PLAN and none of the four new keys.
		val recorder = llmRun()
		recorder.onTick(TickRecord(TickOutcome.TIMEOUT_NOOP, 9.0, timeoutNoOpCause = TimeoutNoOpCause.EMPTY_UNPARSEABLE))
		val schema29 = recorder.finish(RunEndCause.NATURAL_COMPLETION).asLegacyFile(SCHEMA_OF_1413)

		assertThat(schema29.silentCyclesByCause?.get(SilentCycleCause.EMPTY_PLAN.name)).isEqualTo(1L)
		assertThat(schema29.silentCyclesByCause?.keys?.contains(SilentCycleCause.NO_TOOL_CALL.name)).isEqualTo(false)
		assertThat(CleanRunRule.violations(schema29)).isEmpty()
	}

	@ParameterizedTest(name = "a schema-42 file without {0} is incomplete")
	@EnumSource(SilentCycleCause::class, names = ["NO_TOOL_CALL", "PARSE_ERROR", "TRANSPORT", "ITERATIONS_EXHAUSTED"])
	fun `a schema-42 file without an SP11 cause is incomplete`(cause: SilentCycleCause) {
		val complete = llmRun().finish(RunEndCause.NATURAL_COMPLETION)
		val snapshot = complete.copy(silentCyclesByCause = complete.silentCyclesByCause?.minus(cause.name))

		assertThat(complete.schemaVersion).isGreaterThanOrEqualTo(SCHEMA_OF_1635)
		assertThat(CleanRunRule.violations(complete)).isEmpty()
		assertThat(CleanRunRule.violations(snapshot)).containsExactly(CleanRunRule.Violation.INCOMPLETE_COUNTERS)
	}

	@Test
	fun `transport, parse-error, no-tool-call and iteration cycles are silent and count under their own causes`() {
		val recorder = llmRun()
		listOf(
			TimeoutNoOpCause.TRANSPORT,
			TimeoutNoOpCause.TRANSPORT,
			TimeoutNoOpCause.EMPTY_UNPARSEABLE,
			TimeoutNoOpCause.NO_TOOL_CALL,
			TimeoutNoOpCause.ITERATIONS_EXHAUSTED
		).forEachIndexed { index, cause ->
			recorder.onTick(TickRecord(TickOutcome.TIMEOUT_NOOP, 20.0 + index, timeoutNoOpCause = cause))
		}
		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.silentCyclesByCause).isEqualTo(
			causes(
				SilentCycleCause.TRANSPORT to 2L,
				SilentCycleCause.PARSE_ERROR to 1L,
				SilentCycleCause.NO_TOOL_CALL to 1L,
				SilentCycleCause.ITERATIONS_EXHAUSTED to 1L
			)
		)
		assertThat(CleanRunRule.violations(snapshot)).isEmpty()
	}

	@Test
	fun `each silent-cycle cause is required from the schema that introduced it`() {
		assertThat(CleanRunRule.requiredSilentCycleCauseKeys(SCHEMA_BEFORE_1413)).isEqualTo(
			setOf("TIMEOUT", "THINKING_TRUNCATED", "EMPTY_PLAN", "NO_OP")
		)
		assertThat(CleanRunRule.requiredSilentCycleCauseKeys(SCHEMA_OF_1413)).isEqualTo(
			setOf("TIMEOUT", "THINKING_TRUNCATED", "EMPTY_PLAN", "NO_OP", "EXCEPTION", "BREAKER_OPEN")
		)
		assertThat(CleanRunRule.requiredSilentCycleCauseKeys(SCHEMA_OF_1635))
			.isEqualTo(SilentCycleCause.entries.map { it.name }.toSet() - SilentCycleCause.EMPTY_PLAN.name)
		assertThat(SilentCycleCause.EXCEPTION.sinceSchema).isEqualTo(SCHEMA_OF_1413)
		assertThat(SilentCycleCause.BREAKER_OPEN.sinceSchema).isEqualTo(SCHEMA_OF_1413)
		assertThat(SilentCycleCause.EMPTY_PLAN.lastSchema).isEqualTo(SCHEMA_OF_1413)
		listOf(
			SilentCycleCause.NO_TOOL_CALL,
			SilentCycleCause.PARSE_ERROR,
			SilentCycleCause.TRANSPORT,
			SilentCycleCause.ITERATIONS_EXHAUSTED
		).forEach { assertThat(it.sinceSchema, name = it.name).isEqualTo(SCHEMA_OF_1635) }
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_SP11_SILENT_CAUSES).isEqualTo(SCHEMA_OF_1635)
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_JOIN_TIMEOUT).isEqualTo(SCHEMA_OF_1586)
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_PACING).isEqualTo(SCHEMA_OF_1618)
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_FATAL_CAPTURE).isEqualTo(SCHEMA_OF_1625)
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_CONFLICT_OVERLAPS).isEqualTo(SCHEMA_OF_1616)
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_OPERATOR_ROW_COUNTS).isEqualTo(SCHEMA_OF_1729)
		assertThat(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION).isEqualTo(SCHEMA_OF_1823)
	}

	@ParameterizedTest(name = "{0} has the schema it was introduced in")
	@EnumSource(CountedAutomatic::class)
	fun `every counted automatic names the schema that introduced it`(automatic: CountedAutomatic) {
		assertThat(automatic.sinceSchema).isEqualTo(SCHEMA_OF_1476)
	}

	@ParameterizedTest(name = "{0} is required from a pinned schema")
	@EnumSource(ActionAuthor::class)
	fun `every ActionAuthor has a since-schema`(author: ActionAuthor) {
		// The table is written by hand: a new ActionAuthor value without its entry fails here.
		assertThat(CleanRunRule.AUTHOR_SINCE_SCHEMA[author], name = "since-schema of $author").isNotNull()
		assertThat(CleanRunRule.AUTHOR_SINCE_SCHEMA.getValue(author), name = "since-schema of $author")
			.isLessThanOrEqualTo(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION)
	}

	@Test
	fun `a clean run read back from the store stays clean`(
		@TempDir dir: Path
	) {
		val written = llmRun().finish(RunEndCause.NATURAL_COMPLETION)
		DefaultRunSnapshotStore(dir).write(written)

		val read = DefaultRunSnapshotStore(dir).readAll(dir).single()
		assertThat(CleanRunRule.violations(read)).isEmpty()
	}

	@ParameterizedTest(name = "a run that ended {0} is not clean")
	@EnumSource(
		RunEndCause::class,
		names = ["NATURAL_COMPLETION", "ENGINE_STALLED", "DISPATCHER_IDLE", "DISPATCHER_FAILURE_BOUND"],
		mode = EnumSource.Mode.EXCLUDE
	)
	fun `only a natural completion can be clean`(cause: RunEndCause) {
		val snapshot = llmRun().finish(cause)

		assertThat(CleanRunRule.violations(snapshot)).containsExactly(CleanRunRule.Violation.NOT_NATURAL_COMPLETION)
	}

	/** Issue #1485: a watchdog end cause is also the WATCHDOG author's act, so the run fails both rules. */
	@ParameterizedTest(name = "a run that ended {0} is not clean, and its watchdog acted")
	@EnumSource(RunEndCause::class, names = ["ENGINE_STALLED", "DISPATCHER_IDLE", "DISPATCHER_FAILURE_BOUND"])
	fun `a watchdog stop is not a natural completion and is a counted author's act`(cause: RunEndCause) {
		val snapshot = llmRun().finish(cause)

		assertThat(CleanRunRule.violations(snapshot))
			.containsExactly(CleanRunRule.Violation.NOT_NATURAL_COMPLETION, CleanRunRule.Violation.COUNTED_AUTHOR_ACTED)
	}

	@Test
	fun `an in-progress snapshot is not clean`() {
		assertThat(CleanRunRule.isClean(llmRun().snapshot())).isFalse()
	}

	@Test
	fun `a run of the rule-based arm or without a dispatcher is not judged clean`() {
		val ruleBased = recorder(DispatcherArm.RULE_BASED).finish(RunEndCause.NATURAL_COMPLETION)
		val none = recorder(DispatcherArm.NO_DISPATCHER).finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(ruleBased.commandSource).isEqualTo(CommandSource(CommandSourceKind.RULE_BASED, ""))
		assertThat(none.commandSource).isEqualTo(CommandSource(CommandSourceKind.NONE, ""))
		assertThat(CleanRunRule.violations(ruleBased)).containsExactly(CleanRunRule.Violation.NO_COMMAND_SOURCE)
		assertThat(CleanRunRule.violations(none)).containsExactly(CleanRunRule.Violation.NO_COMMAND_SOURCE)
	}

	@Test
	fun `a scripted run carries author LLM and is told apart only by its command source`() {
		val recorder = llmRun()
		recorder.recordCommandSource(CommandSource(CommandSourceKind.SCRIPTED, SCRIPT))
		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.commandSource).isEqualTo(CommandSource(CommandSourceKind.SCRIPTED, SCRIPT))
		assertThat(CleanRunRule.isClean(snapshot)).isTrue()
	}

	@Test
	fun `the command source and the new counters are written and read back`(
		@TempDir dir: Path
	) {
		val recorder = llmRun()
		recorder.recordCommandSource(CommandSource(CommandSourceKind.SCRIPTED, SCRIPT))
		recorder.onCountedAutomatics(mapOf(CountedAutomatic.SWEEP_PHANTOM to 2L))
		val written = recorder.finish(RunEndCause.NATURAL_COMPLETION)
		val path = DefaultRunSnapshotStore(dir).write(written)

		val keys = Json.parseToJsonElement(Files.readString(path)).jsonObject
		assertThat(keys.getValue("commandSource").jsonObject.keys).isEqualTo(setOf("kind", "name"))
		assertThat(keys.getValue("commandSource").jsonObject["kind"]).isEqualTo(JsonPrimitive("SCRIPTED"))
		val read = DefaultRunSnapshotStore(dir).readAll(dir).single()
		assertThat(read).isEqualTo(written)
		assertThat(read.countedAutomatics?.get(CountedAutomatic.SWEEP_PHANTOM.name)).isEqualTo(2L)
		assertThat(read.actionsByAuthor[ActionAuthor.ORPHAN_SWEEP.name]).isEqualTo(2L)
	}

	@Test
	fun `a file of the schema before 1476 reads, aggregates and is never clean`(
		@TempDir dir: Path
	) {
		val current =
			llmRun()
				.finish(RunEndCause.NATURAL_COMPLETION)
				.copy(example = ExampleNames.SHUNTING_LOOP_AI)
		val file = dir.resolve("llm_tool_calling").resolve("20261120-101500-old.json")
		Files.createDirectories(file.parent)
		Files.writeString(file, schemaBefore1476(current))

		val read = DefaultRunSnapshotStore(dir).readAll(dir)
		assertThat(read).hasSize(1)
		val old = read.single()
		assertThat(old.schemaVersion).isEqualTo(SCHEMA_BEFORE_1476)
		assertThat(old.commandSource).isNull()
		assertThat(old.countedAutomatics).isNull()
		assertThat(old.silentCyclesByCause).isNull()
		// The old keys map: the run aggregates with the LLM actions it recorded, and the command source
		// comes from its arm and model.
		val aggregator = RunReportAggregator(DefaultRunSnapshotStore(dir))
		val report = aggregator.aggregate(read)
		assertThat(report.runCount).isEqualTo(1)
		// The run is judged by its own exit bar as before; only the clean-run rule refuses it.
		aggregator.runPassed(old)
		assertThat(old.actionsByAuthorTyped()[ActionAuthor.LLM]).isEqualTo(3L)
		assertThat(ExitPassBars.barFor(old.example)).isNotNull()
		assertThat(old.commandSourceOrDerived()).isEqualTo(CommandSource(CommandSourceKind.LLM, MODEL))
		assertThat(CleanRunRule.isClean(old)).isFalse()
		assertThat(CleanRunRule.violations(old)).containsExactly(CleanRunRule.Violation.SCHEMA_BEFORE_CLEAN_RUN_RULE)
	}

	@Test
	fun `a run with one operator reject is not clean`() {
		val recorder = llmRun()
		recorder.onOperatorRejected(OperatorRejection("RequestRoute", "T1", null, ActionAuthor.LLM, null, 0L))
		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.operatorRejected).isEqualTo(1L)
		assertThat(CleanRunRule.violations(snapshot)).containsExactly(CleanRunRule.Violation.OPERATOR_REJECTED)
	}

	@Test
	fun `operatorRejected is required from schema 52 on, so a schema-51 file without it is still judged`() {
		val current = llmRun().finish(RunEndCause.NATURAL_COMPLETION)
		assertThat(current.operatorRejected).isEqualTo(0L)
		assertThat(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_OPERATOR_REJECTED).isEqualTo(SCHEMA_OF_1619)

		val older = current.copy(schemaVersion = SCHEMA_OF_1619 - 1, operatorRejected = null)
		assertThat(CleanRunRule.isClean(older), name = "schema 51 without the key").isTrue()

		val incomplete = current.copy(operatorRejected = null)
		assertThat(CleanRunRule.violations(incomplete), name = "schema 52 without the key")
			.containsExactly(CleanRunRule.Violation.INCOMPLETE_COUNTERS)
	}

	@Test
	fun `operator rows are counted by approval, expiry and stale refusal, apart from the OPERATOR author totals`() {
		val recorder = llmRun()
		recorder.onOperatorRowTaken(approved = true)
		recorder.onOperatorRowTaken(approved = true)
		recorder.onOperatorRowTaken(approved = false)
		recorder.onOperatorRowStale(approved = true)
		recorder.onOperatorRowStale(approved = false)
		recorder.onOperatorRowStale(approved = false)

		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.schemaVersion).isEqualTo(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION)
		assertThat(snapshot.operatorApproved).isEqualTo(2L)
		assertThat(snapshot.operatorExpired).isEqualTo(1L)
		assertThat(snapshot.operatorApprovedStale).isEqualTo(1L)
		assertThat(snapshot.operatorExpiredStale).isEqualTo(2L)
	}

	/** Issue #1791: the recorder is the applier's sink itself, so a new sink event needs no adapter in the wiring. */
	@Test
	fun `the run recorder counts what reaches it as an operator sink`() {
		val recorder: DispatcherRunRecorder = llmRun()
		val sink: OperatorRejectionSink = recorder

		sink.onOperatorRejected(OperatorRejection("RequestRoute", "T1", null, ActionAuthor.LLM, null, 0L))
		sink.onOperatorRowTaken(approved = true)
		sink.onOperatorRowStale(approved = true)
		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.operatorRejected).isEqualTo(1L)
		assertThat(snapshot.operatorApproved).isEqualTo(1L)
		assertThat(snapshot.operatorApprovedStale).isEqualTo(1L)
	}

	@Test
	fun `a run with no SEMI_AUTO row writes the four operator row counts as zero`() {
		val snapshot = llmRun().finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.operatorApproved).isEqualTo(0L)
		assertThat(snapshot.operatorExpired).isEqualTo(0L)
		assertThat(snapshot.operatorApprovedStale).isEqualTo(0L)
		assertThat(snapshot.operatorExpiredStale).isEqualTo(0L)
	}

	/**
	 * [current] as a schema-16 writer wrote it: schema 16, none of the #1476 keys, and the six authors that
	 * vocabulary had.
	 */
	private fun schemaBefore1476(current: DispatcherRunSnapshot): String {
		val json = Json { encodeDefaults = true }
		val element = json.encodeToJsonElement(DispatcherRunSnapshot.serializer(), current).jsonObject
		val oldAuthors = setOf("LLM", "TIMEOUT_NOOP", "RULE_BASED", "RULE_FALLBACK", "SAFETY_NET", "OPERATOR")
		val byAuthor = element.getValue("actionsByAuthor").jsonObject.filterKeys { it in oldAuthors }
		val old =
			element
				.filterKeys { it !in setOf("commandSource", "countedAutomatics", "silentCyclesByCause") }
				.plus("schemaVersion" to JsonPrimitive(SCHEMA_BEFORE_1476))
				.plus("actionsByAuthor" to JsonObject(byAuthor))
		return JsonObject(old).toString()
	}

	private companion object {
		const val MODEL = "qwen2.5:7b-instruct"
		const val SCRIPT = "perfect-dispatcher"
		const val SCHEMA_BEFORE_1476 = 16
		const val SCHEMA_OF_1476 = 17
		const val SCHEMA_BEFORE_1413 = 40
		const val SCHEMA_OF_1413 = 41
		const val SCHEMA_OF_1635 = 42

		/** Issue #1619: operatorRejected (provisional; the join renumbers). */
		const val SCHEMA_OF_1619 = 52

		/** Issue #1585: the end cause of the dispatcher failure bound. */
		const val SCHEMA_OF_1585 = 43

		/** Issue #1586: the join time-out of the dispatcher thread. */
		const val SCHEMA_OF_1586 = 44

		/** Issue #1618: the pacing figures. */
		const val SCHEMA_OF_1618 = 49

		/** Issue #1625: the in-run FATAL capture. */
		const val SCHEMA_OF_1625 = 50

		/** Issue #1624: the dispatcher queue depths. */
		const val SCHEMA_OF_1624 = 51

		/** Issue #1616: the R40 count (provisional; the join renumbers). */
		const val SCHEMA_OF_1616 = 53

		/** Issue #1714: the failed-after-emission counts (provisional; the join renumbers). */
		const val SCHEMA_OF_1714 = 54

		/** Issue #1729: the operator row counts (provisional; the join renumbers). */
		const val SCHEMA_OF_1729 = 55

		/** Issue #1823: the Java runtime version. */
		const val SCHEMA_OF_1823 = 56

		/** Every cause of the current schema at zero, with [counts] laid over it. */
		fun causes(vararg counts: Pair<SilentCycleCause, Long>): Map<String, Long> =
			SilentCycleCause.carriedAt(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION).associate { it.name to 0L } +
				counts.associate { (cause, count) -> cause.name to count }

		/** [this] as a file of [schema] writes it: the silent-cycle causes by that schema's rule. */
		fun DispatcherRunSnapshot.asLegacyFile(schema: Int): DispatcherRunSnapshot =
			copy(
				schemaVersion = schema,
				silentCyclesByCause = SilentCycleCause.countsFrom(ticksByOutcome, timeoutNoOpByCause, schema)
			)
	}
}
