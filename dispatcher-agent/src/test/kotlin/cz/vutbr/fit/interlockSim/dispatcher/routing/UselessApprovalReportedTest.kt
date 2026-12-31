/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.command.translate.Translation
import cz.vutbr.fit.interlockSim.command.translate.TranslationRefusal
import cz.vutbr.fit.interlockSim.dispatcher.ApplyFailureCode
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandOutcomeText
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.dispatcher.planner.RefusalPoint
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import io.mockk.every
import io.mockk.mockkObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.TimeUnit

/**
 * Issue #1923: an `approve_train` that admits nobody is a refusal with its true reason on every path to the loop:
 * `APPROVE_REJECTED` for a train that is admitted already or is not in the queue, also at a full station, where only a
 * queued train is refused `CAP_EXCEEDED_APPLY`. It is counted once, and it is no decision applied.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class UselessApprovalReportedTest : DispatcherKoinTestBase() {
	private fun run(
		path: ApprovalPath,
		liveCount: Boolean = true,
		script: List<String> = SCRIPT
	) = ApprovalScriptRun(TestFixtures.newShuntingSimulationContext().tracked(), path, script, liveCount).run()

	@ParameterizedTest
	@CsvSource(
		"INLINE, true",
		"INLINE, false",
		"ROUTED_V1, true",
		"ROUTED_V1, false",
		"ROUTED_V2, true",
		"ROUTED_V2, false"
	)
	fun `every approval that admits nobody is refused once with its true reason`(
		path: ApprovalPath,
		liveCount: Boolean
	) {
		val run = run(path, liveCount)

		assertThat(run.approvedAtEnd, name = "approved trains").containsExactly('A', 'B')
		assertThat(run.actionOutcomes.map { it.denial?.code }, name = "action outcomes").isEqualTo(CODES)
		assertThat(run.actionOutcomes.map { it.phase }, name = "phases (only APPLIED restarts the idle clock)")
			.isEqualTo(CODES.map { if (it == null) ActionPhase.APPLIED else ActionPhase.APPLIED_THEN_FAILED })
		assertThat(run.decisionsApplied, name = "decisions the listener heard").containsExactly('A', 'B')
		assertThat(run.waitsStarted, name = "refused-entry waits").containsExactly('C')
		if (path != ApprovalPath.INLINE) {
			assertThat(run.commits.map { (it as? CommitResult.Refused)?.denial?.code }, name = "stamps").isEqualTo(CODES)
		}
	}

	@ParameterizedTest
	@EnumSource(value = ApprovalPath::class, names = ["INLINE", "ROUTED_V1"])
	fun `the V1 outcome carries the true reason`(path: ApprovalPath) {
		val outcomes = run(path).outcomes.flatten().map { it as AppliedOutcome.Approved }

		assertThat(outcomes.map { it.admitted }).isEqualTo(CODES.map { it == null })
		assertThat(outcomes.map { it.reason }).isEqualTo(CODES.map { code -> code?.let(ApplyFailureCode::of) })
	}

	@Test
	fun `the V2 line names the true reason`() {
		val outcomes = run(ApprovalPath.ROUTED_V2).outcomes.map { step -> step.map { it as AppliedOutcome.CommandOutcome } }

		assertThat(outcomes[1].map(CommandOutcomeText::of)).containsExactly(
			"REFUSED (APPROVE_REJECTED, NEVER) — already admitted; approve only queued trains",
			"REFUSED (APPROVE_REJECTED, NEVER) — not in the queue"
		)
		assertThat(outcomes[3].map(CommandOutcomeText::of).take(2)).isEqualTo(outcomes[1].map(CommandOutcomeText::of))
	}

	@Test
	fun `a parent of several parts checks the queue before the capacity in each part`() {
		val run = run(ApprovalPath.ROUTED_ONE_PARENT, script = listOf("AB", "AC", "CA"))

		assertThat(run.commits.map { (it as? CommitResult.Refused)?.denial?.code }, name = "stamps").containsExactly(
			null,
			null,
			DenialCode.APPROVE_REJECTED,
			DenialCode.CAP_EXCEEDED_APPLY,
			DenialCode.CAP_EXCEEDED_APPLY,
			DenialCode.APPROVE_REJECTED
		)
		assertThat(run.actionOutcomes.map { it.denial?.code }, name = "one action outcome per parent")
			.containsExactly(null, DenialCode.APPROVE_REJECTED, DenialCode.CAP_EXCEEDED_APPLY)
		assertThat(run.decisionsApplied, name = "decisions the listener heard").containsExactly('A')
	}

	@Test
	fun `a run that only repeats an approval ends by the idle clock`() {
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		val watchdog = IdleWorkWatchdog(boundSimSeconds = 5.0)
		val run = ApprovalScriptRun(context, ApprovalPath.ROUTED_V1, List(10) { "A" }, idleWatchdog = watchdog).run()

		// Steps are 2 s apart: the repeats after the admission do not restart the clock, so the fourth step is over 5 s.
		assertThat(run.idleFiredAfterSteps).isEqualTo(3)
	}

	@Test
	fun `a refusal of the translator is not an admission and marks only its own command`() {
		lateinit var run: ApprovalScriptRun
		mockkObject(CommandTranslator) {
			every { CommandTranslator.translate(any(), any(), any(), any(), any(), any(), any()) } answers
				{
					val command = thirdArg<List<HighLevelCommand>>().single()
					Translation(
						LowLevelBatch(0L, 0L, 0L, emptyList()),
						listOf(TranslationRefusal(0L, command, 0L, Denial.Plain(DenialCode.UNKNOWN_TRAIN, "unknown"))),
						emptyList()
					)
				}
			run = run(ApprovalPath.INLINE, script = listOf("A"))
		}

		assertThat(run.approvedAtEnd).isEmpty()
		val outcome = run.actionOutcomes.single()
		assertThat(outcome.phase to outcome.refusedAt)
			.isEqualTo(ActionPhase.REJECTED_BY_VALIDATOR to RefusalPoint.TRANSLATION)
		assertThat((run.outcomes.single().single() as AppliedOutcome.Approved).admitted).isEqualTo(false)
		assertThat(run.v1Message(step = 0).lines()[1], name = "V1 line as before")
			.isEqualTo("- approve_train for \"A\": applied.")
	}

	private companion object {
		/** Two repeats in one drain and across drains, an unknown train; then the same at a full station. */
		val SCRIPT = listOf("AA", "AX", "B", "AXC")

		/** The denial code of each approval of [SCRIPT]; `null` for an admission. */
		val CODES =
			listOf(
				null,
				DenialCode.APPROVE_REJECTED,
				DenialCode.APPROVE_REJECTED,
				DenialCode.APPROVE_REJECTED,
				null,
				DenialCode.APPROVE_REJECTED,
				DenialCode.APPROVE_REJECTED,
				DenialCode.CAP_EXCEEDED_APPLY
			)
	}
}
