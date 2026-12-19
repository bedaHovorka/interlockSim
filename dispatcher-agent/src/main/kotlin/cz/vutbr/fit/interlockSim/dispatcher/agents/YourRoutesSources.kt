/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.OrphanReservationSweeper
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import org.koin.core.scope.Scope

/**
 * The inputs of the V2 YOUR ROUTES block (Issue #1249) as the [KoogAgentFactory] Koin binding resolves them: pure
 * functions, so the binding and its wiring test read the same values.
 */
internal object YourRoutesSources {
	/** The model profile's warning lead time in simulated seconds (#1587); `null` flags no route. */
	fun warningLeadOf(profile: DispatcherModelProfile): Double? = profile.warningLeadTimeSimSeconds

	/**
	 * The orphan sweeper's deadline per owner (`OrphanReservationSweeper.deadlineOf`, ruling D3), when the wiring
	 * layer published a sweeper on [scope]; `null` (no sweeper) shows the kernel deadline alone.
	 */
	fun deadlineSourceOf(scope: Scope): ((String) -> Double?)? =
		scope.publishedOrNull<OrphanReservationSweeper>()?.let { it::deadlineOf }
}
