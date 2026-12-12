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
 * The run figures of the route renewals (Issue #1589 row (b); railway-civil-engineer 2026-12-08: no cap, the count is
 * the evidence), kept by the route records and written to the run record.
 *
 * @property routeRenewals Every renewal carried out in the run.
 * @property maxRenewalsOfOneRoute The largest number of renewals one route reached.
 * @property longestRenewedRouteUnenteredSeconds The longest time, in simulated seconds from its set second, a renewed
 *   route stayed set while its train had not entered it: seen at each renewal of the route, when the route was freed,
 *   and for a route still live at the run end. A route never renewed adds nothing, so a run without a renewal has 0.
 * @since Issue #1589
 */
data class RouteRenewalTotals(
	val routeRenewals: Int,
	val maxRenewalsOfOneRoute: Int,
	val longestRenewedRouteUnenteredSeconds: Double
) {
	companion object {
		/** The figures of a run without a renewal. */
		val NONE: RouteRenewalTotals = RouteRenewalTotals(0, 0, 0.0)
	}
}
