/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import cz.vutbr.fit.interlockSim.lang.vocab.Aspect
import cz.vutbr.fit.interlockSim.lang.vocab.TrainRoute

/**
 * The intermediate form of one kernel outcome on its way to the port's
 * [cz.vutbr.fit.interlockSim.ports.RouteRequestResult]: [toRouteResponse] builds it from a
 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult], and the
 * port's `classifyDenial` reads it — either GRANTED with the reserved block list, or DENIED with a
 * reason and a typed [DenialCause].
 *
 * Internal to `:core` since Issue #1460, which deleted the public facade interface that used to
 * declare it (SP3.1 #1456 Q4). #1464 merges it into the single
 * `ReservationResult.toRouteRequestResult` mapping (Q8).
 *
 * @since Issue #572 (SP3.4 — Goal 10); a top-level internal type since Issue #1460
 */
internal sealed interface RouteResponse {
	/**
	 * The route was reserved.
	 *
	 * @property clearedAspect The aspect reported for the entry signal (always `Volno` on the
	 *   endpoint path; the reservation lit the signals itself).
	 * @property lockedRoute   The reserved route, one entry per reserved block (unnamed blocks
	 *   included), for the port's `blocksCount`.
	 */
	data class Granted(
		val clearedAspect: Aspect,
		val lockedRoute: TrainRoute
	) : RouteResponse

	/**
	 * Machine-readable cause of a [Denied] response — the discriminant a caller branches on,
	 * as opposed to [Denied.reason], which is prose for a human operator or an LLM.
	 *
	 * Each subtype carries **only payloads that already existed** in the kernel result it is
	 * built from; nothing here is newly computed, and populating it changes no decision
	 * (Issue #834, task alpha-7a).
	 *
	 * @since Issue #834 (SP2c.11 — Goal 10, task alpha-7a)
	 */
	sealed interface DenialCause {
		/**
		 * No topological path connects the requested endpoints. Maps from
		 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.NoPathExists].
		 *
		 * Permanent for the requested endpoint pair: retrying is pointless.
		 */
		data object NoPath : DenialCause

		/**
		 * A topological path exists but every candidate was blocked (OCCUPIED or RESERVED by
		 * other trains). Maps from
		 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.AllPathsBlocked].
		 *
		 * The only genuinely retryable denial cause: contention clears on its own.
		 *
		 * @property attemptedPaths Number of topological candidate paths that were checked —
		 *   the kernel's own `candidatePaths.size`, forwarded unchanged. A denial with no
		 *   candidate-path count behind it is never this — it names its own cause
		 *   ([UnresolvedEndpoint]).
		 */
		data class AllPathsBlocked(
			val attemptedPaths: Int
		) : DenialCause

		/**
		 * A path exists but a block along it is already owned by another train. Maps from
		 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.Conflict].
		 *
		 * Only string identifiers are carried, so no live domain object escapes the kernel.
		 *
		 * @property blockName     Name of the conflicting block, or `null` if it is unnamed.
		 * @property existingOwner Name of the train that already owns that block.
		 */
		data class Conflict(
			val blockName: String?,
			val existingOwner: String
		) : DenialCause

		/**
		 * The requested origin bounds none of the blocks the train holds or occupies, so it
		 * could never reach the route no matter how long it waits. Maps from
		 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.NonContiguousStart].
		 *
		 * Must never be re-sorted into [Conflict] or [AllPathsBlocked]: it is a dispatcher
		 * **output** defect, and folding it into a contention counter is exactly what Issue
		 * #893 stopped. The offending origin name is not repeated here — the port already
		 * knows it (it is the caller's own `fromEndpointName`) and [Denied.reason] names it
		 * and every legal alternative.
		 *
		 * @since Issue #893 (phase alpha, task A-R1b), carved out as its own cause by
		 *   Issue #834 task alpha-7a.
		 */
		data object NonContiguousStart : DenialCause

		/**
		 * The request was **permanently** impossible, not merely busy; the impossibility classes
		 * are listed on
		 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.GeometricallyImpossible],
		 * which this maps from.
		 *
		 * Deliberately distinct from [AllPathsBlocked]: that one is ordinary contention and
		 * clears on its own; this one will not, while the network topology and signal facings
		 * stay as they are. Must never be re-sorted into [AllPathsBlocked] (Issue #903).
		 *
		 * @property reason English explanation of which permanent-impossibility class fired.
		 * @since Issue #903
		 */
		data class GeometricallyImpossible(
			val reason: String
		) : DenialCause

		/**
		 * Every candidate was refused because it either does not continue the route the train already
		 * holds or is geometrically impossible, and at least one candidate diverged. Maps from
		 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.DivergesFromHeldRoute].
		 *
		 * Deliberately distinct from [AllPathsBlocked]: no block was busy, so retrying the same
		 * request cannot succeed while the stored route ends at the same target. The caller has
		 * to extend from the held target or cancel the route first. Nothing was reserved,
		 * thrown or cleared. Must never be re-sorted into [AllPathsBlocked] (Issue #1066).
		 *
		 * @property heldTarget Name of the stored route's target separator.
		 * @property reason English explanation of the divergence.
		 * @since Issue #1066
		 */
		data class DivergesFromHeldRoute(
			val heldTarget: String,
			val reason: String
		) : DenialCause

		/**
		 * The refusal never reached pathfinding: the port could not resolve [endpointName] to an
		 * InOut or Semaphore of this network ([unresolvedEndpointDenial]), so no reservation was
		 * attempted and no candidate-path count or owning train exists to report.
		 *
		 * Permanent for the requested name: retrying is pointless until the caller names an
		 * endpoint that exists. Distinct from [NoPath], which means the topology was searched
		 * and holds no path.
		 *
		 * @property endpointName The requested endpoint name that did not resolve, verbatim.
		 * @since Issue #973
		 */
		data class UnresolvedEndpoint(
			val endpointName: String
		) : DenialCause
	}

	/**
	 * The route was **denied**; nothing was reserved.
	 *
	 * @property reason English human-readable reason (e.g., "Block U7 occupied by train 42").
	 *   Czech is permitted only as inline, genuinely untranslatable railway technical terms — see
	 *   the project CLAUDE.md "Language: English Only" rule. **Prose only** — never parse it;
	 *   branch on [cause] instead.
	 * @property cause Machine-readable discriminant for this denial (Issue #834, task alpha-7a).
	 */
	data class Denied(
		val reason: String,
		val cause: DenialCause
	) : RouteResponse
}
