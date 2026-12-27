/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.RouteTableBuilder
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import org.junit.jupiter.api.Tag
import org.koin.core.component.get
import kotlin.test.Test

/**
 * Issue #1657: a route set for a queued train before its admission must let the train start.
 *
 * The script on `shuntingLoop` (`vyhybna.xml`, the inline CI twin, O = N = D, with the station's route table)
 * admits the first generated train and sends it out by `A`, as `ScriptedPlannerScripts.shuntingLoopTwoTrains`
 * does. The second train waits queued at `A`. At [EARLY_TICK] the script sets a route for it, and one tick
 * later it approves the train.
 *
 * - From its entry InOut (`A -> doB1`): the train enters on admission and runs the route (it reaches the
 *   station track `k1`).
 * - From a station signal (`zB -> doA1`): before #1657 the route was granted (a queued train has no
 *   footprint, so the kernel's contiguity check passes vacuously, ruling D8), and on admission the entry
 *   route `A -> zA` was refused as non-contiguous, so the train never left `A`. Now the translator refuses
 *   the route `ORIGIN_NOT_AT_TRAIN_POSITION` (pinned by `QueuedTrainOriginRefusedTest`): it never reaches the
 *   drain, and the train enters on admission.
 */
@Tag("integration-test")
class QueuedTrainEarlyRouteStartsTest : CommonKoinTestBase() {
	private class Run(
		val waiting: String,
		val commits: List<CommandCommit>,
		val frontSections: List<String?>
	) {
		/** The route commands of the waiting train that reached the drain. */
		val waitingRoutes: List<CommandCommit>
			get() = commits.filter { (it.command as? LowLevelCommand.SetRoute)?.train == waiting }

		/**
		 * The train has a front section within [ENTRY_TICKS] control ticks of its admission. Bounded: a stranded
		 * train would enter only after the kernel expired its unusable route at the 60 s TTL.
		 */
		val enteredSoonAfterAdmission: Boolean
			get() = frontSections.take(ENTRY_TICKS).any { it != null }
	}

	private fun newContext(): DefaultSimulationContext =
		CommonTestFixtures
			.parseSimulationContext(NetworkResources.VYHYBNA_XML, get())
			.tracked()
			.also { it.getInOuts() }

	/** Runs [planner] as the inline CI twin on a fresh `vyhybna.xml` loop and returns the commands the drain took. */
	private fun runPlanner(planner: ScriptedPlanner): List<CommandCommit> {
		val context = newContext()
		val loop = ShuntingLoop(context, END_TIME)
		val commits = mutableListOf<CommandCommit>()
		wireInlineCommandSource(context, loop, planner, RouteTableBuilder.build(context), ActionAuthor.LLM) {
			commits += it
		}
		context.setMainProcess(loop)
		context.run()
		return commits
	}

	private fun run(
		from: String,
		to: String,
		nextHop: Pair<String, String>? = null
	): Run {
		val approveTick = if (nextHop == null) EARLY_TICK + 1 else EARLY_TICK + 2
		val frontSections = mutableListOf<String?>()
		lateinit var waiting: String
		val planner =
			ScriptedPlanner.ruleDriven("queued-early-route") { observation, trains ->
				if (observation.tick > EARLY_TICK + 1) {
					frontSections +=
						observation.snapshot.trainPositions
							.firstOrNull { it.trainId == waiting }
							?.frontSectionName
				}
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

					EARLY_TICK -> {
						waiting = trains.nameOf(2)
						listOf(HighLevelCommand.ReservePath(waiting, from, to))
					}

					approveTick -> {
						listOf(HighLevelCommand.ApproveTrain(waiting))
					}

					EARLY_TICK + 1 -> {
						listOfNotNull(nextHop?.let { (from2, to2) -> HighLevelCommand.ReservePath(waiting, from2, to2) })
					}

					else -> {
						emptyList()
					}
				}
			}
		val commits = runPlanner(planner)
		return Run(waiting, commits, frontSections)
	}

	@Test
	fun `a route set from the entry InOut before admission lets the queued train start`() {
		val run = run("A", "doB1")

		val early = run.waitingRoutes.single()
		assertThat(early.result).isInstanceOf<CommitResult.RouteRequested>()
		assertThat(run.enteredSoonAfterAdmission, name = ENTERED).isTrue()
		assertThat("k1" in run.frontSections, name = "the train reached k1 on its early route").isTrue()
	}

	@Test
	fun `a route from a station signal for a queued train is refused and the train still starts`() {
		val run = run("zB", "doA1")

		assertThat(run.enteredSoonAfterAdmission, name = ENTERED).isTrue()
		assertThat(run.waitingRoutes, name = "routes of the waiting train that reached the drain").isEmpty()
	}

	/**
	 * A through run set in two hops before the admission (traffic-simulation-expert, Phase 4 F1): `A -> zA` from
	 * the entry InOut, then `zA -> doB1`, contiguous with the route the queued train already holds. The second hop
	 * is the kernel's to judge, as it is once the train is admitted; the train enters and runs through.
	 */
	@Test
	fun `a two-hop route set before admission is granted and the queued train runs through`() {
		val run = run("A", "zA", nextHop = "zA" to "doB1")

		assertThat(run.waitingRoutes.size, name = "both hops reached the drain").isEqualTo(2)
		run.waitingRoutes.forEach {
			val result = it.result
			assertThat(
				result is CommitResult.RouteRequested && result.result is RouteRequestResult.Reserved,
				name = "hop ${it.command} is reserved ($result)"
			).isTrue()
		}
		assertThat(run.enteredSoonAfterAdmission, name = ENTERED).isTrue()
		assertThat("k1" in run.frontSections, name = "the train reached k1 on its pre-set route").isTrue()
	}

	/**
	 * The approved twin: the first train is held in the station until the second is generated, then sent out by
	 * `A`. The second is approved while the first still holds the entry block `kA`, so it is approved but has not
	 * entered and holds no route; one tick later the script sets `zA -> doB1` for it. Before #1657 that route was
	 * granted (its footprint is empty too) and the train stood at `A` until the kernel expired the route at the
	 * TTL. Now the translator refuses it, and the train enters as soon as the first train has left `kA`.
	 */
	@Test
	fun `a route from a station signal for an approved train that has not entered is refused and the train starts`() {
		val frontSections = mutableListOf<String?>()
		var generatedAt = -1L
		var waiting = ""
		val commits =
			runPlanner(
				ScriptedPlanner.ruleDriven("approved-not-entered-early-route") { observation, trains ->
					val tick = observation.tick
					if (generatedAt < 0 && tick > 2L && observation.queuedTrains.isNotEmpty()) generatedAt = tick
					if (waiting.isNotEmpty()) {
						frontSections +=
							observation.snapshot.trainPositions
								.firstOrNull { it.trainId == waiting }
								?.frontSectionName
					}
					when {
						tick == 2L -> {
							listOf(HighLevelCommand.ApproveTrain(trains.nameOf(1)))
						}

						generatedAt < 0 -> {
							emptyList()
						}

						tick == generatedAt -> {
							listOf(HighLevelCommand.ReservePath(trains.nameOf(1), "zB", "doA1"))
						}

						tick == generatedAt + 4 -> {
							listOf(HighLevelCommand.ReservePath(trains.nameOf(1), "doA1", "A"))
						}

						tick == generatedAt + 6 -> {
							waiting = trains.nameOf(2)
							listOf(HighLevelCommand.ApproveTrain(waiting))
						}

						tick == generatedAt + 7 -> {
							listOf(HighLevelCommand.ReservePath(waiting, "zA", "doB1"))
						}

						else -> {
							emptyList()
						}
					}
				}
			)
		val run = Run(waiting, commits, frontSections)

		assertThat(frontSections.take(2).all { it == null }, name = "the entry block was busy at the admission").isTrue()
		assertThat(frontSections.take(BUSY_ENTRY_TICKS).any { it != null }, name = ENTERED).isTrue()
		assertThat(run.waitingRoutes, name = "routes of the waiting train that reached the drain").isEmpty()
	}

	private companion object {
		const val ENTERED = "the train entered soon after its entry block was free"

		/** 20 s: the first train leaves `kA` within a few ticks; the 60 s TTL is 30 ticks after the route. */
		const val BUSY_ENTRY_TICKS = 10

		/** The tick the early route is set at: the first train has left the loop by then. */
		const val EARLY_TICK: Long = 28L
		const val END_TIME = 120L

		/** 10 s: the entry route of a free entry block is granted at the first worker pass after admission. */
		const val ENTRY_TICKS = 5
	}
}
