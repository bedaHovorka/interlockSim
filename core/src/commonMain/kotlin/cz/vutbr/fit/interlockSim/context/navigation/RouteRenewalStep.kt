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

/**
 * The kernel half of a route renewal (Issue #1589 row (a), owner ruling R33; command-model ADR part 1b §1b.2):
 * the route record of one live route counts one more renewal. Its own interface because [PathReservationService]
 * is at its detekt function budget.
 *
 * The record half only: the expiry clocks of the owner's holding are restarted by the caller through the context's
 * [ExpiryClocks] (`DefaultNetworkActuatorPort.renewRouteById`), the one seam a hold also stops them through
 * (#1484). A renewal frees nothing and reserves nothing: no block, switch, signal, PathInfo or route id changes,
 * and the route keeps the second it was set ([HeldRoute.setAtSimTime]).
 *
 * @since Issue #1589
 */
interface RouteRenewalStep {
	/**
	 * Count one renewal of the live route [routeId] and return the route after it ([HeldRoute.renewals] one
	 * higher), or `null` when no live route has that id (never issued, freed, or released by an automatic: such a
	 * route is dead and is never revived). Runs on the simulation thread at the drain.
	 *
	 * The default throws, so a service that cannot renew says so.
	 *
	 * @throws UnsupportedOperationException from the default implementation.
	 */
	fun renewRoute(routeId: Long): HeldRoute? =
		throw UnsupportedOperationException("renewRoute is not supported by this service")

	/**
	 * The renewal figures of the run (Issue #1589 row (b)) for the run record: a renewed route still live is sampled at
	 * [liveRoutesAt], the run end (`null`: not sampled). The default is [RouteRenewalTotals.NONE]: a service that
	 * cannot renew has no renewal to count.
	 */
	fun routeRenewalTotals(liveRoutesAt: Double?): RouteRenewalTotals = RouteRenewalTotals.NONE
}
