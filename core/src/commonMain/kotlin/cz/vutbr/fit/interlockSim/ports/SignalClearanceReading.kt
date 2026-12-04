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

/**
 * Which train a proceed signal is cleared for (Issue #1469): one entry per semaphore that shows an
 * allowing aspect cleared by the reservation flow for a train, captured into
 * [SimulationSnapshot.signalClearances].
 *
 * A proceed aspect no train owns (a constant semaphore, a signal cleared outside the reservation flow)
 * has no entry; its aspect is still in [SimulationSnapshot.semaphores].
 *
 * @property semaphoreName The semaphore's name, as [SemaphoreReading.name] (the join key).
 * @property clearedForTrainId The train the proceed aspect was cleared for.
 * @since Issue #1469 (Goal 9B)
 */
data class SignalClearanceReading(
	val semaphoreName: String,
	val clearedForTrainId: String
)
