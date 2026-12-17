/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsOnly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.ReservationExpired
import cz.vutbr.fit.interlockSim.context.navigation.onReservationExpired
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.dispatcher.planner.AuthoredAction
import cz.vutbr.fit.interlockSim.dispatcher.planner.CleanRunRule
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSourceKind
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.QueuedRouteRenewalScript
import cz.vutbr.fit.interlockSim.dispatcher.testutil.finishScriptedRun
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.wireInlineCommandSource
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The scripted CI test of Issue #1589: the [cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner] of #1479 drives
 * `shuntingLoop` through [wireInlineCommandSource], the inline CI twin (O = N = D). The first generated train is
 * admitted and leaves by `A`, so the run completes naturally. The second waits in the queue (not held, not in a dwell)
 * for the rest of the run, far longer than the 60 s TTL, with its route `zA -> doB1` set ahead of it (a queued
 * train's route, one of the cases the renewal is for).
 *
 * - The script renews the waiting route in time (every 40 s): no [ReservationExpired] event occurs, every renewal is
 *   carried out, and the run is clean by [CleanRunRule] (a renewal is not a counted automatic).
 * - The same script without the renewals is not clean: the kernel expires the waiting route at the TTL, an `EXPIRY`
 *   act.
 *
 * The run JSON is the twin's: a scripted LLM-arm recorder, every carried-out command recorded as an `LLM` action, the
 * counted automatics and the end cause taken from the run record ([finishScriptedRun], as `runScriptedThroughQueue`
 * does).
 */
@Tag("integration-test")
class RenewInTimeScriptedRunTest : DispatcherKoinTestBase() {
	private class ScriptedInlineRun(
		val snapshot: DispatcherRunSnapshot,
		val commits: List<CommandCommit>,
		val expired: List<ReservationExpired>
	)

	private fun runInline(script: QueuedRouteRenewalScript): ScriptedInlineRun {
		val context: DefaultSimulationContext = TestFixtures.newShuntingSimulationContext().tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, END_TIME)
		val recorder =
			DefaultDispatcherRunRecorder(
				runId = "scripted-${script.planner.name}",
				arm = DispatcherArm.LLM_TOOL_CALLING,
				params = RunParameters(0L, 0, 0.0, Int.MAX_VALUE, "scripted:${script.planner.name}", null)
			).also { it.recordCommandSource(CommandSource(CommandSourceKind.SCRIPTED, script.planner.name)) }
		val commits = mutableListOf<CommandCommit>()
		val expired = mutableListOf<ReservationExpired>()
		context.onReservationExpired { expired += it }
		wireInlineCommandSource(context, loop, script.planner, RouteTable.EMPTY, ActionAuthor.LLM) { commit ->
			commits += commit
			if (commit.result !is CommitResult.Refused && commit.result !is CommitResult.NotCarried) {
				recorder.onActionOutcome(
					ActionOutcome(
						ActionPhase.APPLIED,
						null,
						AuthoredAction(commit.command.author, "script", commit.command::class.simpleName.orEmpty(), commit.cycleId)
					)
				)
			}
		}
		context.setMainProcess(loop)
		context.run()
		val record = checkNotNull(context.getMetricsServices().getMetricsCollectionService().runRecord())
		return ScriptedInlineRun(recorder.finishScriptedRun(record), commits, expired)
	}

	@Test
	fun `a waiting train's route renewed in time does not expire and the run is clean`() {
		val script = QueuedRouteRenewalScript("renew-in-time", RENEW_EVERY_TICKS, firstTrainRuns = true)

		val run = runInline(script)

		assertThat(run.expired, name = "ReservationExpired events").isEmpty()
		val renewals = run.commits.filter { it.command is LowLevelCommand.RenewRoute }
		assertThat(renewals.size, name = "renewals carried out").isEqualTo(script.renewalsEmitted)
		assertThat(renewals.size, name = "renewals").isGreaterThan(1)
		assertThat(renewals.map { it.result }.toSet(), name = "renewal results").containsOnly(CommitResult.Done)
		assertThat(END_TIME - script.setAtSimTime, name = "the route waited longer than the TTL").isGreaterThan(TTL_SECONDS)
		assertThat(run.snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.NATURAL_COMPLETION)
		assertThat(run.snapshot.railwayOutcome.trainsExited, name = "trains exited").isEqualTo(1L)
		assertThat(run.snapshot.railwayOutcome.routeRenewals, name = "renewals recorded")
			.isEqualTo(script.renewalsEmitted.toLong())
		assertThat(CleanRunRule.violations(run.snapshot), name = "clean-run violations").isEmpty()
	}

	@Test
	fun `the same script without the renewals lets the route expire and is not clean`() {
		val script = QueuedRouteRenewalScript("no-renewal", renewEveryTicks = null, firstTrainRuns = true)

		val run = runInline(script)

		assertThat(run.expired, name = "ReservationExpired events").isNotEmpty()
		assertThat(run.commits.any { it.command is LowLevelCommand.RenewRoute }, name = "renewals").isFalse()
		assertThat(CleanRunRule.violations(run.snapshot), name = "clean-run violations")
			.contains(CleanRunRule.Violation.COUNTED_AUTHOR_ACTED)
	}

	private companion object {
		/** 40 s: inside the 60 s TTL. */
		const val RENEW_EVERY_TICKS = 20L
		const val TTL_SECONDS = 60.0
		const val END_TIME = 200L
	}
}
