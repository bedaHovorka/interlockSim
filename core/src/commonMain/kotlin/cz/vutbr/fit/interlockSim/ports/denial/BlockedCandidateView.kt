/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports.denial

/**
 * What held one candidate of a contention refusal: its blocks first, in scan order, then its switch
 * claims. A candidate is free once every blocker has gone; a request is granted once any candidate is.
 *
 * @property candidateIndex the candidate's position in the request's candidate list
 * @property blockers [ConflictKind.BLOCK] and [ConflictKind.SWITCH] elements
 * @since Issue #1464
 */
data class BlockedCandidateView(
	val candidateIndex: Int,
	val blockers: List<ConflictElement>
)
