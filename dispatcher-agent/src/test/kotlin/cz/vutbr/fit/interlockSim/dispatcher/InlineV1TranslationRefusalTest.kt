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
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.ScriptedQueueRun
import cz.vutbr.fit.interlockSim.dispatcher.testutil.runScriptedThroughQueue
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.GeneratedTrains
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Since Issue #1657 the translator refuses a V1 `ReservePath` / `RequestRoute` for a train that has not entered when
 * its origin is a station signal (`ORIGIN_NOT_AT_TRAIN_POSITION`). The inline applier of the CI twins (a route table
 * with InOuts, [DispatchDecisionApplier.applyCommands]) used to turn that refusal into an `IllegalStateException`
 * that killed the main process (ruling of the #1584a / #1657 fork, 2026-12-14). It is now a denial, recorded the
 * way the routed path records a translator refusal: refused at `TRANSLATION`, no failed reservation, no live route,
 * and no entry in the duplicate guard, so the same route carried out later is not skipped.
 *
 * `shuntingLoop` (`vyhybna.xml`): the first generated train is still queued at its entry InOut at the first ticks;
 * `zB -> doA1` is the route `ScriptedPlannerScripts.shuntingLoopTwoTrains` sets for it right after its admission.
 */
@Tag("integration-test")
class InlineV1TranslationRefusalTest : DispatcherKoinTestBase() {
	private fun run(rule: (Long, GeneratedTrains) -> List<HighLevelCommand>): Pair<ScriptedQueueRun, List<CommandCommit>> {
		val commits = mutableListOf<CommandCommit>()
		val run =
			runScriptedThroughQueue(
				context = TestFixtures.newShuntingSimulationContext().tracked(),
				planner = ScriptedPlanner.ruleDriven("inline-v1-refusal") { observation, trains -> rule(observation.tick, trains) },
				endTime = END_TIME,
				commitObserver = { commits += it }
			)
		return run to commits
	}

	@Test
	fun `a refused V1 route on the inline twin is a denial, not a crash`() {
		val (run, commits) =
			run { tick, trains ->
				if (tick == REFUSED_TICK) listOf(HighLevelCommand.ReservePath(trains.nameOf(1), "zB", "doA1")) else emptyList()
			}

		assertThat(run.snapshot.translationRefusalsByCode.orEmpty()[DenialCode.ORIGIN_NOT_AT_TRAIN_POSITION.name])
			.isEqualTo(1L)
		assertThat(commits.count { it.command is LowLevelCommand.SetRoute }, name = "routes set").isEqualTo(0)
		assertThat(run.loop.getFailedReservations(), name = "failed reservations").isEqualTo(0)
	}

	@Test
	fun `refused ReservePath and RequestRoute are denials and the same route is carried out once the train is in`() {
		val (run, commits) =
			run { tick, trains ->
				val train = { trains.nameOf(1) }
				when (tick) {
					REFUSED_TICK -> listOf(HighLevelCommand.ReservePath(train(), "zB", "doA1"))
					REFUSED_TICK + 1 -> listOf(HighLevelCommand.RequestRoute(train(), "zB", "doA1"))
					REFUSED_TICK + 2 -> listOf(HighLevelCommand.ReservePath(train(), "zB", "doA1"))
					ADMIT_TICK -> listOf(HighLevelCommand.ApproveTrain(train()))
					ADMIT_TICK + 1 -> listOf(HighLevelCommand.ReservePath(train(), "zB", "doA1"))
					else -> emptyList()
				}
			}

		val snapshot = run.snapshot
		assertThat(
			snapshot.translationRefusalsByCode.orEmpty()[DenialCode.ORIGIN_NOT_AT_TRAIN_POSITION.name],
			name = "refused"
		).isEqualTo(3L)
		assertThat(
			snapshot.denialsByCode.orEmpty()[DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET.name] ?: 0L,
			name = "skipped"
		).isEqualTo(0L)
		assertThat(run.loop.getFailedReservations(), name = "failed reservations").isEqualTo(0)
		val routes = commits.filter { it.command is LowLevelCommand.SetRoute }
		assertThat(routes.size, name = "routes set").isEqualTo(1)
		val result = routes.single().result
		assertThat(
			result is CommitResult.RouteRequested && result.result is RouteRequestResult.Reserved,
			name = "the route after admission is reserved ($result)"
		).isEqualTo(true)
	}

	private companion object {
		const val REFUSED_TICK = 2L
		const val ADMIT_TICK = 6L
		const val END_TIME = 60L
	}
}
