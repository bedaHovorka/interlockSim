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
 * One live route as a value (Issue #1469): the blocks one granted route request added, the train
 * that holds them, and whether it has entered them.
 *
 * The value twin of the kernel's `context.navigation.HeldRoute`, captured into
 * [SimulationSnapshot.routes] on the simulation thread. It holds names and section ids only, never a
 * live separator, block or train, so it is safe to read on any thread (#1467 spec §2).
 *
 * @property routeId The route id, `R<n>`: unique in the run, issued in grant order and never reused.
 * @property trainId The train that holds the route.
 * @property fromName The name of the separator the route starts at; when the train held a route
 *   already, it is that route's [toName].
 * @property toName The name of the route's target separator.
 * @property sectionIds The [BlockOccupancyReading.sectionId] of every block the route still holds, in
 *   path order. It shrinks as the train's tail passes, on a partial release and on an expiry; it is
 *   never empty, because a route whose last block goes is gone.
 * @property entered `true` once the train has stood on a block of the route.
 * @property innerPointNames The named points (signals of either facing, switches, InOuts) between two
 *   consecutive blocks of [sectionIds], in path order: the points the train still runs over on this route,
 *   since the held blocks begin at the train's rearmost block on it. Neither end of the route is listed
 *   ([fromName] and [toName] are); an unnamed point is left out. The far-side rule of `hold_train` reads them
 *   (Issue #1483): such a point is ahead of the train's tail.
 * @property setAtSimTime The simulated second the route was set (`HeldRoute.setAtSimTime`); a renewal never changes it
 *   (Issue #1589).
 * @property renewals How many times the route was renewed (`HeldRoute.renewals`, Issue #1589).
 * @property expiresAtSimTime The simulated second at which the kernel reservation expiry acts on the holding of
 *   [trainId] when nothing else happens (`ExpiryDeadlineQuery`, Issue #1249). The clocks are per train, so every
 *   route of one owner carries the same value; `null` when no expiry clock runs (a hold is live on the owner, or
 *   it is not judged).
 * @since Issue #1469 (Goal 9B); [innerPointNames] since Issue #1483; [setAtSimTime], [renewals] and
 *   [expiresAtSimTime] since Issue #1249
 */
data class RouteReading(
	val routeId: String,
	val trainId: String,
	val fromName: String,
	val toName: String,
	val sectionIds: List<String>,
	val entered: Boolean,
	val innerPointNames: List<String> = emptyList(),
	val setAtSimTime: Double = 0.0,
	val renewals: Int = 0,
	val expiresAtSimTime: Double? = null
)
