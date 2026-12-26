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
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.CompletedDeferredCancel
import cz.vutbr.fit.interlockSim.context.navigation.ReservationExpired
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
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
import cz.vutbr.fit.interlockSim.dispatcher.testutil.finishScriptedRun
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.wireInlineCommandSource
import cz.vutbr.fit.interlockSim.testutil.GeneratedTrains
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The scripted CI run of Issue #1664: a dispatcher that cancels once is clean by [CleanRunRule].
 *
 * The script is the one of `QueuedRouteRenewalScript` (#1589) on `shuntingLoop`: the first generated train runs and
 * leaves by `A`; the second waits in the queue with its route `A -> doB1` set at the control tick 28, its entry signal
 * at proceed, so the route is approach-locked (*přibližovací závěr*). One tick later the script cancels the route by its
 * id, once. The kernel defers the cancel (the route's only block is approach-locked) and, once the booking window has
 * ended, completes it by itself (the time release, *časové rušení závěru*): no re-issue, no `EXPIRY` at the TTL, no
 * `ORPHAN_SWEEP` -- the run is clean. Before #1664 the route stayed set until C1 expired it at the TTL, an `EXPIRY` act.
 */
@Tag("integration-test")
class CancelOnceScriptedRunTest : DispatcherKoinTestBase() {
	private class Run(
		val snapshot: DispatcherRunSnapshot,
		val commits: List<CommandCommit>,
		val expired: List<ReservationExpired>,
		val completed: List<CompletedDeferredCancel>,
		val heldAtEnd: Int
	)

	/** The waiting train's name, read when its route is set. */
	private var waitingTrain: String? = null

	/** Admits and routes the first train out by `A`, sets the waiting route at tick 28 and cancels it once at 29. */
	private fun commandsAt(
		observation: DispatchLoopSnapshot,
		trains: GeneratedTrains
	): List<HighLevelCommand> =
		when (observation.tick) {
			2L -> {
				listOf(HighLevelCommand.ApproveTrain(trains.nameOf(1)))
			}

			3L -> {
				listOf(HighLevelCommand.ReservePath(trains.nameOf(1), "zB", "doA1"))
			}

			7L -> {
				listOf(HighLevelCommand.ReservePath(trains.nameOf(1), "doA1", "A"))
			}

			RESERVE_TICK -> {
				waitingTrain = trains.nameOf(WAITING_TRAIN)
				listOf(HighLevelCommand.ReservePath(trains.nameOf(WAITING_TRAIN), "A", "doB1"))
			}

			CANCEL_TICK -> {
				observation.snapshot.routes
					.filter { it.trainId == trains.nameOf(WAITING_TRAIN) }
					.map { HighLevelCommand.CancelRoute(it.routeId) }
			}

			else -> {
				emptyList()
			}
		}

	private fun runInline(): Run {
		val planner = ScriptedPlanner.ruleDriven("cancel-once", ::commandsAt)
		val context: DefaultSimulationContext = TestFixtures.newShuntingSimulationContext().tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, END_TIME)
		val recorder =
			DefaultDispatcherRunRecorder(
				runId = "scripted-${planner.name}",
				arm = DispatcherArm.LLM_TOOL_CALLING,
				params = RunParameters(0L, 0, 0.0, Int.MAX_VALUE, "scripted:${planner.name}", null)
			).also { it.recordCommandSource(CommandSource(CommandSourceKind.SCRIPTED, planner.name)) }
		val commits = mutableListOf<CommandCommit>()
		val expired = mutableListOf<ReservationExpired>()
		context.onReservationExpired { expired += it }
		val routeTable = buildRouteTable(context)
		wireInlineCommandSource(context, loop, planner, routeTable, ActionAuthor.LLM) { commit ->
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
		val service = context.getRoutingServices().getPathReservationService()
		return Run(
			recorder.finishScriptedRun(record),
			commits,
			expired,
			service.completedDeferredCancels(),
			service.getReservedBlocks(checkNotNull(waitingTrain) { "the waiting route was never set" }).size
		)
	}

	@Test
	fun `a route cancelled once in its approach lock is completed by the kernel and the run is clean`() {
		val run = runInline()

		val cancels = run.commits.filter { it.command is LowLevelCommand.ReleaseRoute }
		assertThat(cancels.size, name = "cancels issued").isEqualTo(1)
		val release = cancels.single().result
		assertThat(release, name = "the cancel's result").isInstanceOf(CommitResult.RouteReleased::class)
		assertThat((release as CommitResult.RouteReleased).release.deferredBlockIds, name = "deferred by approach locking")
			.isNotEmpty()
		val done = run.completed.single()
		assertThat(done.author, name = "the author of the completion").isEqualTo(ActionAuthor.LLM)
		assertThat(run.expired, name = "ReservationExpired events").isEmpty()
		assertThat(run.heldAtEnd, name = "reservations left at the end").isEqualTo(0)
		assertThat(run.snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.NATURAL_COMPLETION)
		assertThat(CleanRunRule.violations(run.snapshot), name = "clean-run violations").isEmpty()
	}

	private companion object {
		const val RESERVE_TICK = 28L
		const val CANCEL_TICK = 29L
		const val WAITING_TRAIN = 2
		const val END_TIME = 200L
	}
}
