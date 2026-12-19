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

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult
import cz.vutbr.fit.interlockSim.ports.denial.DenialClass
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.GeometricReason
import kotlin.test.Test

/**
 * `MultiTrainLoop.EntryFailure.lastDenial` (#1463 Q4, TSE 3; Issue #1464 PR-B): the typed denial of the last
 * `reservePath` result for any class, `NO_ROUTE_EXISTS` synthesized when no call was made, and
 * `UNRESOLVED_ENDPOINT` for an unknown InOut. `MultiTrainLoop` behaviour does not change.
 */
class EntryFailureLastDenialTest {
	private fun failure(
		kind: MultiTrainLoop.EntryFailureKind,
		lastResult: ReservationResult?
	) = MultiTrainLoop.EntryFailure("T1", "A", "B", kind, 1, lastResult, 3.0)

	@Test
	fun noRouteWithoutAReservePathCallIsSynthesizedAsNoRouteExists() {
		val denial = failure(MultiTrainLoop.EntryFailureKind.NO_ROUTE, null).lastDenial

		assertThat(denial?.code).isEqualTo(DenialCode.NO_ROUTE_EXISTS)
		assertThat(denial?.detail).isEqualTo("No path exists: A → B")
	}

	@Test
	fun noRouteAfterAnOverBudgetSearchIsRouteSearchInconclusive() {
		val denial =
			failure(
				MultiTrainLoop.EntryFailureKind.NO_ROUTE,
				ReservationResult.RouteSearchInconclusive(nodeBudget = 100, expandedNodes = 101, alternatives = emptyList())
			).lastDenial

		assertThat(denial?.code).isEqualTo(DenialCode.ROUTE_SEARCH_INCONCLUSIVE)
	}

	@Test
	fun geometricallyImpossibleCarriesItsReason() {
		val reason = "START semaphore faces away"
		val denial =
			failure(
				MultiTrainLoop.EntryFailureKind.GEOMETRICALLY_IMPOSSIBLE,
				ReservationResult.GeometricallyImpossible(
					reason,
					PathReservationService.GeometricFailure(GeometricReason.REAR_FACING_START, 0, "S1", emptyList(), reason)
				)
			).lastDenial

		assertThat(denial?.code).isEqualTo(DenialCode.GEOMETRICALLY_IMPOSSIBLE)
		assertThat(denial?.detail).isEqualTo(reason)
	}

	@Test
	fun exhaustedAttemptsEndingOnAReplanRefusalKeepTheirClass() {
		val denial =
			failure(
				MultiTrainLoop.EntryFailureKind.ATTEMPTS_EXHAUSTED,
				ReservationResult.NonContiguousStart("A", "A is not contiguous", legalStarts = listOf("S2"))
			).lastDenial

		assertThat(denial?.code).isEqualTo(DenialCode.ORIGIN_NOT_CONTIGUOUS)
		assertThat(denial?.denialClass).isEqualTo(DenialClass.REPLAN)
		assertThat(denial?.alternatives).isEqualTo(listOf("S2"))
	}

	@Test
	fun exhaustedAttemptsWithoutAReservePathCallHaveNoDenial() {
		assertThat(failure(MultiTrainLoop.EntryFailureKind.ATTEMPTS_EXHAUSTED, null).lastDenial).isNull()
	}

	@Test
	fun anUnknownInOutIsAnUnresolvedEndpoint() {
		val denial =
			MultiTrainLoop
				.EntryFailure(null, "A", "Z", MultiTrainLoop.EntryFailureKind.UNKNOWN_IN_OUT, 0, null, 0.0)
				.lastDenial

		assertThat(denial?.code).isEqualTo(DenialCode.UNRESOLVED_ENDPOINT)
	}
}
