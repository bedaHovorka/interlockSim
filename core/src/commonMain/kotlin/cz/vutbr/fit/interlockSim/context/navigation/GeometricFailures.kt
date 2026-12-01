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
 * Permanent geometric impossibilities seen while trying a request's candidate paths.
 *
 * The classes of impossibility are listed at
 * [PathReservationService.ReservationResult.GeometricallyImpossible]; the permanence gate that
 * consumes the two facts below is `DefaultPathReservationService.classifyExhaustedAttempt`.
 *
 * Two facts, deliberately kept apart (Issue #937):
 * - [reason] is the **first** one hit, because a geometric reason is the most informative
 *   thing to report and later candidates must not overwrite it (the Issue #903 ruling, which
 *   still stands for reporting).
 * - [count] is how many candidates hit one: permanence is an AND over candidates (see the gate above).
 *
 * Shared by [DefaultPathReservationService.reservePath], the candidate screening in
 * [RouteCandidateScreen], [CandidateCommitter]'s switch-configuration and G4 failure recorders and the
 * service's attempt classification (Issue #1210, SP12.9).
 *
 * Since Issue #1464 [first] carries the first failure machine-readably next to its text, additively:
 * [reason] stays, because divergent failures reuse this type with no geometric reason. Invariant:
 * `first == null || first.detail == reason`; both keep the first-wins rule.
 *
 * @property reason First geometric failure reason, or `null` if no candidate hit one.
 * @property count Number of candidates that failed geometrically.
 * @property first The first failure, classified; `null` when no candidate hit one, or for divergent failures.
 */
internal data class GeometricFailures(
	val reason: String? = null,
	val count: Int = 0,
	val first: PathReservationService.GeometricFailure? = null
) {
	/**
	 * Folds the failures of a later screen into these: this side's reason stays first (Issue #903),
	 * the counts add up (Issue #937). Used to fold the Step 1.4 START screen and the Step 1.5 END
	 * screen into one record (Issue #1378).
	 */
	operator fun plus(later: GeometricFailures): GeometricFailures =
		if (reason != null) {
			GeometricFailures(reason, count + later.count, first)
		} else {
			GeometricFailures(later.reason, count + later.count, later.first)
		}
}

/**
 * Records one geometric candidate failure: keeps the first [failure] (its detail is the reported reason),
 * increments the count (Issue #903 for the reason, Issue #937 for the count). Only a classified failure can
 * be recorded as geometric (Issue #1464), so `first.detail == reason` holds by construction. Extracted so
 * each call site stays a single line: the two screens in [RouteCandidateScreen] and [CandidateCommitter]'s
 * switch-configuration and G4 failure recorders.
 */
internal fun recordGeometricFailureOnce(
	current: GeometricFailures,
	failure: PathReservationService.GeometricFailure
): GeometricFailures =
	if (current.reason != null) {
		current.copy(count = current.count + 1)
	} else {
		GeometricFailures(failure.detail, current.count + 1, failure)
	}

/**
 * Records one divergent candidate failure (Issue #1066): the first [reason] wins, the count goes up. A
 * divergence has no geometric reason, so it records no [GeometricFailures.first].
 */
internal fun recordDivergentFailureOnce(
	current: GeometricFailures,
	reason: String
): GeometricFailures =
	if (current.reason != null) {
		current.copy(count = current.count + 1)
	} else {
		GeometricFailures(reason, current.count + 1)
	}
