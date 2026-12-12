/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.sim.Train

/**
 * The state the far-side check of a give-way hold reads at the drain D: the railway after the earlier commands
 * of the same drain (command-model ADR part 1 P4, part 2 §2.5; Issue #1581). The loop's published snapshot is
 * the state before the drain, so a route freed, a route set or a train admitted earlier in the drain is not in it.
 *
 * Each call captures the live railway through a perception port of its own: built once, on the first call, and
 * never registered or handed out. The loop's published observation and the arm's perception port (its
 * `latestCaptured`) are never written, so what every other reader sees does not change. The capture is stamped
 * with the published tick, which is D (the drain runs in the control step that published it).
 *
 * It takes the loop's callbacks, not the loop, so the arm factory (`armCommandExecution`, Issue #1582) builds it
 * from the same references it gets for the hold port.
 *
 * Simulation thread only: the capture reads live state.
 *
 * @param activeTrains the loop's active trains (`ShuntingLoop.getApprovedTrains`)
 * @param published the loop's published snapshot (`ShuntingLoop.latestDispatchLoopSnapshot`)
 * @since Issue #1581 (Goal 9B Order 7)
 */
internal class LiveDrainState(
	private val env: SimulationEnvironment,
	private val activeTrains: () -> List<Train>,
	private val published: () -> DispatchLoopSnapshot
) : () -> DispatchLoopSnapshot {
	private val perception: DefaultNetworkPerceptionPort by lazy {
		DefaultNetworkPerceptionPort(env = env, activeTrains = activeTrains)
	}

	override fun invoke(): DispatchLoopSnapshot = drainStateOf(published(), perception.captureSnapshot())
}

/**
 * [published] with its railway replaced by [live]: the queued list is the published one, less every train that is
 * active in [live] (a train admitted earlier in the drain is active, not queued); the tick and the block inputs
 * stay as published.
 */
internal fun drainStateOf(
	published: DispatchLoopSnapshot,
	live: SimulationSnapshot
): DispatchLoopSnapshot {
	val active = live.trainPerceptions.map { it.trainId }.toSet()
	return published.copy(
		queuedTrains = published.queuedTrains.filterNot { it.trainId in active },
		snapshot = live
	)
}
