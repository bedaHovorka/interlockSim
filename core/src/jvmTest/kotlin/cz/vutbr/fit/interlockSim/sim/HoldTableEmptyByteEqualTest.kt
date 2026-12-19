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
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * ADR part 2 §2.5 (#895): the hold is evaluated in `ShuntingLoop.iteration`, after `expireStaleReservations`
 * and before the tick's observation is published, and with an empty hold table that evaluation is a no-op.
 *
 * - The synchronous wiring installs a [DefaultTrainLifecyclePort] as the loop's [TrainHoldEvaluator].
 * - It is called once per control step, before the publication of that step (it sees the previous tick).
 * - A whole `shuntingLoop` run with the evaluator gives the same counters and the same drained commands, in
 *   the same order, as the same run with no evaluator.
 * - With an empty hold table the held-signal marks and the expiry clocks of #1484 stay empty for the whole run:
 *   no signal is marked, no train is frozen and none has a clock floor, so every proceed writer and every expiry
 *   clock reads exactly as before them (Issue #1484 row (a), ruling C1).
 */
@Tag("integration-test")
class HoldTableEmptyByteEqualTest : KoinTestBase() {
	private class Run(
		val loop: ShuntingLoop,
		val commits: List<CommandCommit>
	) {
		/**
		 * The run's counters and drained commands, with each train named by its order in the run: the train
		 * names count on across the runs of one JVM (`Train #53` in one run is `Train #68` in the next).
		 */
		fun fingerprint(): List<Any> {
			val commitLines = commits.map { "${it.drainTick} ${it.command} ${it.result}" }
			val first = commitLines.flatMap { line -> TRAIN.findAll(line).map { it.groupValues[1].toInt() } }.min()

			fun renamed(text: String) = TRAIN.replace(text) { "Train #${it.groupValues[1].toInt() - first}" }
			return listOf(
				loop.getTrainsEntered(),
				loop.getTrainsExited(),
				loop.getAllBlockTransitions().map { (train, count) -> renamed(train) to count }.toMap(),
				loop.getFailedReservations(),
				loop.getMaxConcurrentTrains(),
				commitLines.map(::renamed)
			)
		}
	}

	private fun runLoop(beforeRun: (DefaultSimulationContext, ShuntingLoop) -> Unit = { _, _ -> }): Run {
		val commits = mutableListOf<CommandCommit>()
		val context = loadVyhybnaContext()
		context.getInOuts()
		val loop = ShuntingLoop(context, END_TIME)
		wireSynchronousDispatcher(context, loop, commitObserver = commits::add)
		context.setMainProcess(loop)
		beforeRun(context, loop)
		context.run()
		return Run(loop, commits)
	}

	@Test
	fun `the synchronous wiring installs the train-lifecycle port as the hold evaluator`() {
		runLoop { _, loop -> assertThat(loop.holdEvaluator).isNotNull().isInstanceOf<DefaultTrainLifecyclePort>() }
	}

	@Test
	fun `the hold evaluation runs once per control step before that step is published`() {
		val seenTicks = mutableListOf<Long>()
		val published =
			runLoop { _, loop ->
				val port = checkNotNull(loop.holdEvaluator)
				loop.holdEvaluator =
					object : TrainHoldEvaluator by port {
						override fun evaluateHolds() {
							seenTicks += loop.getLatestObservation().tick
							port.evaluateHolds()
						}
					}
			}.loop.getLatestObservation().tick

		assertThat(seenTicks.size.toLong(), name = "evaluations").isEqualTo(published)
		assertThat(
			seenTicks,
			name = "ticks seen by the evaluation"
		).containsExactly(*(0L until published).toList().toTypedArray())
	}

	@Test
	fun `a run with an empty hold table equals the run with no hold evaluation`() {
		val withEvaluation = runLoop()
		val withoutEvaluation = runLoop { _, loop -> loop.holdEvaluator = null }

		assertThat(withEvaluation.commits.size, name = "drained commands").isGreaterThan(0)
		assertThat(withEvaluation.loop.getTrainsExited(), name = "trains exited").isGreaterThan(0)
		assertThat(withEvaluation.fingerprint()).isEqualTo(withoutEvaluation.fingerprint())
	}

	@Test
	fun `an empty hold table leaves the held-signal marks and the expiry clocks empty for the whole run`() {
		var checkedSteps = 0
		var checkedTrains = 0
		val run =
			runLoop { context, loop ->
				val port = checkNotNull(loop.holdEvaluator)
				val routing = context.getRoutingServices()
				val semaphores = context.cellsOfType<DynamicRailSemaphore>()
				loop.holdEvaluator =
					object : TrainHoldEvaluator by port {
						override fun evaluateHolds() {
							port.evaluateHolds()
							checkedSteps++
							check(semaphores.none(routing.getHeldSignalMarks()::isHeldSignal)) { "a signal is marked held" }
							loop.getApprovedTrains().forEach { train ->
								checkedTrains++
								check(!routing.getExpiryClocks().isFrozen(train.name)) { "${train.name} is frozen" }
								check(routing.getExpiryClocks().floor(train.name) == null) { "${train.name} has a floor" }
							}
						}
					}
			}

		assertThat(run.loop.getTrainsExited(), name = "trains exited").isGreaterThan(0)
		assertThat(checkedSteps, name = "control steps checked").isGreaterThan(0)
		assertThat(checkedTrains, name = "train readings checked").isGreaterThan(0)
	}

	private companion object {
		const val END_TIME = 600L
		val TRAIN = Regex("Train #(\\d+)")
	}
}
