/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.watchdog

/**
 * The progress a run publishes for the engine-liveness guard (Issue #1485): kDisco has no heartbeat API and is
 * frozen, so interlockSim publishes the simulated time itself. The simulation thread writes it at the top of every
 * controlled step; the guard thread reads it. One writer, one reader, so a volatile field is enough.
 *
 * @since Issue #1485 (Goal 9B SP5.12)
 */
class RunHeartbeat(
	initialSimTime: Double = 0.0
) {
	@kotlin.concurrent.Volatile
	private var published: Double = initialSimTime

	/** The simulated time last published. */
	val simTime: Double
		get() = published

	/** Publish [simTime]; simulation thread only. */
	fun publish(simTime: Double) {
		published = simTime
	}
}

/**
 * What the guard hands the run owner's `engineStallSink` when a cancelled run did not return within the grace
 * period (Issue #1485): the owner writes the minimal run JSON from it.
 *
 * @property simTime The last simulated time the run published: where simulated time stopped.
 */
data class EngineStallReport(
	val simTime: Double
)
