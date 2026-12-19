/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.navigation

import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore

/**
 * Which train a proceed signal is cleared for (Issue #1469, ruling R2.3): the read-only view of the
 * cleared-signal ledger. Split out of [PathReservationService] to keep that interface within the detekt
 * function budget, as [BlockOwnerQuery] and [BlockReleaseSteps] are.
 */
fun interface SignalClearanceQuery {
	/**
	 * The train [semaphore]'s proceed aspect was cleared for, or `null` (Issue #1469, ruling R2.3):
	 * the owner this service's cleared-signal ledger records for it, but only while [semaphore] shows an
	 * allowing aspect. A semaphore at STOP, and a proceed aspect the ledger never recorded (a constant
	 * semaphore, a write outside the reservation flow), give `null`.
	 *
	 * A per-semaphore read: the ledger itself never leaves the kernel.
	 */
	fun signalClearedFor(semaphore: DynamicRailSemaphore): String?
}
