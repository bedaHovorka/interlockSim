/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchObservation

/**
 * Projects a published tick-stamped record into the [DispatchObservation] a planning cycle
 * consumes: the record's snapshot, queued trains and both block-input lists pair 1:1 — the
 * record is the observation's only source, so every field comes from the same sim tick
 * (Issue #1354).
 *
 * [DispatchLoopSnapshot.tick] is deliberately not carried over: it is bookkeeping only, and no
 * decision logic may branch on it (ruling #1354-b). The observation keeps its freshness
 * semantics through its [DispatchObservation.snapshot] simTime.
 *
 * This is a pure field pairing. Calling it on a record whose [DispatchLoopSnapshot.snapshot] is
 * [SimulationSnapshot.EMPTY] produces an observation of the same uselessness — publication
 * guards (ruling #1354-a) stay at the call sites that need them (`AgentLoopDriver` waits for a fresh record).
 *
 * The `LatestObservationReader` seam that also read through this projection lost its last user with the rule
 * fallback (Issue #1413) and was removed (kotlin-tech-lead, Phase 4 F9).
 */
fun DispatchLoopSnapshot.toDispatchObservation(): DispatchObservation =
	DispatchObservation(
		snapshot = snapshot,
		unapprovedTrains = queuedTrains,
		innerBlockInputs = innerBlockInputs,
		outerBlockInputs = outerBlockInputs
	)
