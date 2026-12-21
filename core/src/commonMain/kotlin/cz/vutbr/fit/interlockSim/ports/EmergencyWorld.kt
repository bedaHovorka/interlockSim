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

import cz.vutbr.fit.interlockSim.command.ActionAuthor

/**
 * A live route as the emergency channel reads it at D (Issue #1484): the #1469 route record, read on the simulation
 * thread with no snapshot.
 *
 * @property trainId the owner of the route
 * @property startName the name of the route's start (a signal or an InOut); `null` when it has no name
 * @property entered whether some train has stood on a block of the route
 * @since Issue #1484 (Goal 9B SP5.11)
 */
data class EmergencyRouteState(
	val trainId: String,
	val startName: String?,
	val entered: Boolean
)

/**
 * What the emergency channel reads and writes of the live railway, on the simulation thread at D (Issue #1484;
 * command-model ADR part 2 §2.6). A signal is named by its separator name; an InOut name stands for its entry
 * signal (`inSemaphore`).
 *
 * @since Issue #1484 (Goal 9B SP5.11)
 */
interface EmergencyWorld {
	/** The live route [routeId] (`R<n>`), or `null` when no live route has that id (freed, never issued). */
	fun route(routeId: String): EmergencyRouteState?

	/** The next signal ahead of [train] (the signal it stands at or the next one), or `null` when none is left. */
	fun nextSignalOf(train: String): String?

	/**
	 * Puts [signal] to STOP on behalf of [train] and latches it (the emergency-stop mark of `ClearedSignalLedger`):
	 * no proceed writer clears it until a dispatcher route set from it lifts the latch ([liftEmergencyStop]) or the
	 * run ends. The latch is stamped with the drain [drainTick] of this act (Issue #1615). `false` when no such
	 * signal can show STOP.
	 */
	fun emergencyStop(
		signal: String,
		train: String,
		drainTick: Long
	): Boolean

	/**
	 * Lifts the emergency-stop latch of the signal [startName] stands for, for a regular route command of drain
	 * [drainTick]; nothing when it is not latched, and nothing when the latch was set by an act of this same drain
	 * (Issue #1615: a command that did not set the latch cannot lift it).
	 *
	 * @return whether a latch was lifted, so the caller can [relatchEmergencyStop] when its route is not granted
	 */
	fun liftEmergencyStop(
		startName: String,
		drainTick: Long
	): Boolean

	/**
	 * Latches the signal [startName] stands for at STOP again, after [liftEmergencyStop] for a dispatcher route set
	 * from it that was not granted (ruling E7: only the commit of such a route lifts the latch). The relatched latch
	 * carries no stamp (no drain owns it; Issue #1615): even a regular command of the drain that relatched may lift
	 * it through the normal rule, because a stamp it could still own is always older than any later drain.
	 */
	fun relatchEmergencyStop(startName: String)

	/**
	 * The Warnings entry of one emergency act (severity WARNING, never CRITICAL, so the Warnings tab does not take
	 * focus) and its log line: [what] was done to [train] at [signal] by [author].
	 */
	fun announce(
		train: String,
		signal: String,
		author: ActionAuthor?,
		what: String
	)
}
