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

import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock

/**
 * One live route record as the kernel reads it (Issue #1469, ruling R2.4): the blocks one successful
 * commit added, which of them the owner still holds, and whether a train has entered the route.
 *
 * A copy: changing the registry later does not change a [HeldRoute] already read. Live types are
 * allowed here because this is the kernel; only `ports` turns them into names (`RouteReading`).
 *
 * @property id The route id, unique for the registry's life and issued in grant order from 1.
 * @property trainId The owning train.
 * @property from The start of the PathInfo segment the commit registered; it equals the previous
 *   route's [to] when the train already held a route.
 * @property to The commit's target.
 * @property blocks The blocks of the route the owner still holds, in the commit's path order. Never
 *   empty: a route whose last block goes is deleted.
 * @property entered true once some train has stood on a block of the route at any registry touch of
 *   it (a latch that never resets, ruling R1 (b)) — in practice the owner, since no kernel flow
 *   lets a foreign train stand on a block another train holds.
 * @property setAtSimTime The simulated second the route was set (its commit). A renewal never changes it
 *   (Issue #1589).
 * @property renewals How many times the route was renewed (`RenewRoute`, Issue #1589); no cap, the count is the
 *   evidence.
 */
data class HeldRoute(
	val id: Long,
	val trainId: String,
	val from: DynamicPathSeparator,
	val to: DynamicPathSeparator,
	val blocks: List<DynamicTrackBlock>,
	val entered: Boolean,
	val setAtSimTime: Double = 0.0,
	val renewals: Int = 0
)
