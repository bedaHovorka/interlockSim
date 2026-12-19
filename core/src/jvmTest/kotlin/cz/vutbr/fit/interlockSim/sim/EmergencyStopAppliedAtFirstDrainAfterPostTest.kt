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
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
import cz.vutbr.fit.interlockSim.testutil.wireLaggedCommandSource
import org.junit.jupiter.api.Tag
import org.koin.core.component.get
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test

/**
 * `EmergencyStopAppliedAtFirstDrainAfterPostTest` (the #1450 ruling, with the KTL sign-off): an emergency command
 * posted from another thread is applied at the first drain after it is posted. The hook is a `ControlStepListener`
 * wrapper with two latches around the arm's real listener: at drain P, after the real drain, it opens latch A and
 * blocks on latch B; a poster thread waits on A, posts, and opens B after `post` returns. So the simulation thread
 * cannot publish or drain P + 1 before the post, with no sleep. Every wait has a timeout with a failing assertion,
 * and the aspects are read on the simulation thread inside the wrapper.
 *
 * On `shuntingLoop` (`vyhybna.xml`) with the two-train script; the first train's route `zB -> doA1` is set at tick 3.
 */
@Tag("integration-test")
class EmergencyStopAppliedAtFirstDrainAfterPostTest : CommonKoinTestBase() {
	private class Run(
		val commits: List<CommandCommit>,
		val aspects: Map<Long, Signal>,
		val posted: Boolean
	)

	/** Runs the script with lag [lag]; at drain [postAt] a poster thread posts what [post] makes. */
	private fun run(
		lag: Int,
		postAt: Long,
		post: (DefaultSimulationContext, EmergencyCommandQueue, String) -> Unit
	): Run {
		val context: DefaultSimulationContext =
			CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME)
		val planner = ScriptedPlannerScripts.shuntingLoopTwoTrains()
		val commits = mutableListOf<CommandCommit>()
		val pipeline = wireLaggedCommandSource(context, loop, planner, lag) { commits += it }
		val queue = checkNotNull(pipeline.emergency).queue
		val zB = context.cellsOfType<DynamicRailSemaphore>().single { it.name == "zB" }
		val aspects = mutableMapOf<Long, Signal>()
		val latchA = CountDownLatch(1)
		val latchB = CountDownLatch(1)
		var posted = false
		val real = checkNotNull(loop.controlStepListener)
		loop.controlStepListener =
			ControlStepListener {
				real.onControlStep()
				val tick = loop.getLatestObservation().tick
				aspects[tick] = zB.signal
				if (tick == postAt) {
					latchA.countDown()
					check(latchB.await(LATCH_SECONDS, TimeUnit.SECONDS)) { "the poster did not post in time" }
				}
			}
		val poster =
			Thread({
				check(latchA.await(LATCH_SECONDS, TimeUnit.SECONDS)) { "drain P was not reached in time" }
				post(context, queue, planner.generatedTrains.nameOf(1))
				posted = true
				latchB.countDown()
			}, "emergency-poster")
		poster.start()
		context.setMainProcess(loop)
		context.run()
		poster.join(LATCH_SECONDS * 1_000)
		return Run(commits, aspects, posted)
	}

	private fun routeIdOf(
		context: DefaultSimulationContext,
		train: String
	): String =
		"R" +
			context.scope
				.get<PathReservationRegistry>()
				.heldRoutes()
				.first { it.trainId == train }
				.id

	@Test
	fun `an emergency cancel posted after drain P is applied at drain P + 1`() {
		// The route id is read under latch A, while the simulation thread blocks; nothing else touches the registry.
		val run =
			run(lag = 0, postAt = P) { context, queue, train ->
				queue.post(LowLevelCommand.EmergencyCancel(routeIdOf(context, train), ActionAuthor.LLM, 0L))
			}

		assertThat(run.posted, name = "posted").isTrue()
		val commit = run.commits.single { it.isEmergency }
		assertThat(listOf(commit.emergencyPostedTick, commit.drainTick)).containsExactly(P, P + 1)
		assertThat(run.aspects[P]?.isAllowing(), name = "zB after drain P").isEqualTo(true)
		assertThat(run.aspects[P + 1], name = "zB after drain P + 1").isEqualTo(Signal.STOP)
	}

	@Test
	fun `an emergency hold posted after drain P is applied at drain P + 1`() {
		val run =
			run(lag = 0, postAt = P) { _, queue, train ->
				queue.post(LowLevelCommand.EmergencyHold(train, ActionAuthor.EMERGENCY_SYSTEM, 0L))
			}

		val commit = run.commits.single { it.isEmergency }
		assertThat(listOf(commit.emergencyPostedTick, commit.drainTick)).containsExactly(P, P + 1)
		assertThat(commit.result).isEqualTo(CommitResult.Held)
	}

	@Test
	fun `a stale batch and an emergency command at one drain - the batch is refused, the emergency commits first`() {
		// Lag 3 > K = 2: the batch translated at tick 3 drains stale at tick 6; the post after drain 5 drains at 6.
		val run =
			run(lag = STALE_LAG, postAt = STALE_DRAIN - 1) { _, queue, train ->
				queue.post(LowLevelCommand.EmergencyHold(train, ActionAuthor.EMERGENCY_SYSTEM, 0L))
			}

		val atDrain = run.commits.filter { it.drainTick == STALE_DRAIN }
		assertThat(atDrain.first().isEmergency, name = "the emergency command first").isTrue()
		// Every main batch of this run is stale, so the train is never admitted and the hold is refused at commit;
		// the channel is exempt from STALE_SNAPSHOT: it is carried out, not refused stale.
		assertThat((atDrain.first().result as? CommitResult.Refused)?.denial is Denial.Stale, name = "not stale")
			.isEqualTo(false)
		val stale = atDrain.drop(1)
		assertThat(stale.isNotEmpty() && stale.all { (it.result as? CommitResult.Refused)?.denial is Denial.Stale })
			.isTrue()
	}

	private companion object {
		const val P = 4L
		const val STALE_LAG = 3
		const val STALE_DRAIN = 6L
		const val LATCH_SECONDS = 30L
	}
}
