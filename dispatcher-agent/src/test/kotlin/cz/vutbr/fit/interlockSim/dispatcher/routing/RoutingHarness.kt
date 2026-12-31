/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): a hand-driven simulation thread for the routing-thread tests.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.mockk
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * The LLM arm's routed path with the test thread as the simulation thread: [step] publishes the next tick and
 * runs the applier's control step, the drain D of that tick. The routing thread is real and runs beside it.
 * Nothing waits for the routing thread inside [step]; a test that needs the routing thread to have posted
 * waits on [awaitPosted] between steps, which only the test thread does.
 *
 * Every command is an `approve_train`, which reaches no port: [admitted] records each admission.
 *
 * [startPipeline]: whether the harness starts the pipeline's one run itself (Issue #1585: a pipeline runs once).
 */
class RoutingHarness(
	hooks: RoutingThreadHooks = RoutingThreadHooks.NONE,
	startPipeline: Boolean = true
) : AutoCloseable {
	/** The tick the simulation thread published last: the snapshot N the routing thread reads, and D at a drain. */
	@Volatile
	var tick: Long = 0L
		private set

	/** How many times the routing thread read the published snapshot. */
	@Volatile
	var snapshotReads: Int = 0
		private set

	private val posted = Semaphore(0)

	/** Admitted trains, in drain order. */
	val admitted: MutableList<String> = CopyOnWriteArrayList()

	/** The outcomes the next cycle's observation reads. */
	val outcomes = AppliedOutcomeChannel()

	/** Every action outcome the applier reported. */
	val actionOutcomes: MutableList<ActionOutcome> = CopyOnWriteArrayList()

	private fun published(): DispatchLoopSnapshot = DispatchLoopSnapshot.EMPTY.copy(tick = tick)

	val pipeline: RoutedPipeline =
		RoutedPipeline(
			snapshotSource = {
				snapshotReads++
				published()
			},
			hooks =
				object : RoutingThreadHooks {
					override fun beforeTranslate(batch: HighLevelCycleBatch) = hooks.beforeTranslate(batch)

					override fun beforePost(batch: LowLevelBatch) = hooks.beforePost(batch)

					override fun afterPost(batch: LowLevelBatch) {
						hooks.afterPost(batch)
						posted.release()
					}
				},
			routeTable = RouteTable.EMPTY
		)

	val applier =
		DispatchDecisionApplier(
			queue = DirectDecisionHandOff(),
			networkActuator = mockk<NetworkActuatorPort>(relaxed = true),
			onApproveTrain = admitting { admitted += it },
			outcomeSink = outcomes,
			actionOutcomeSink = { actionOutcomes += it },
			snapshotSource = ::published,
			routed = pipeline,
			routeTable = RouteTable.EMPTY
		)

	init {
		// The pipeline runs once (Issue #1585): a test that starts it itself (a runtime's bracket) passes false.
		if (startPipeline) pipeline.start()
	}

	/** Publishes the next tick and drains at it; returns D. Never waits for the routing thread. */
	fun step(): Long {
		tick++
		applier.onControlStep()
		return tick
	}

	/**
	 * The dispatcher thread's hand-off of one cycle observed at the current tick: `approve_train` for each of
	 * [trains].
	 */
	fun handOver(vararg trains: String): HighLevelCycleBatch? =
		pipeline.handOff.handOverCycle(
			observedTick = tick,
			decisions = trains.map { HighLevelCommand.ApproveTrain(it) },
			author = ActionAuthor.LLM,
			reason = ""
		)

	/** Test thread only: waits until the routing thread has posted [count] more batches. */
	fun awaitPosted(count: Int = 1): Boolean = posted.tryAcquire(count, AWAIT_SECONDS, TimeUnit.SECONDS)

	override fun close() = pipeline.close()

	companion object {
		/** A bound on a test-thread wait, never an assertion on a duration. */
		const val AWAIT_SECONDS: Long = 30L

		/** Awaits [latch] under [AWAIT_SECONDS]; `false` means the latch never opened. */
		fun await(latch: CountDownLatch): Boolean = latch.await(AWAIT_SECONDS, TimeUnit.SECONDS)
	}
}
