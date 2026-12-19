/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult
import cz.vutbr.fit.interlockSim.context.navigation.PreconditionChange
import cz.vutbr.fit.interlockSim.context.navigation.PreconditionChangeKind
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.GeometricReason
import kotlin.test.Test

/**
 * Pins how both refusal types map onto the one [FailedReservationKind] breakdown (Issue #1304,
 * Goal 6 SP6): the dispatcher-level [RouteRequestResult] that `ShuntingLoop` counts and the
 * kernel-level [ReservationResult] that `MultiTrainLoop` sees. A success maps to `null`. The kernel
 * `Conflict` needs a live block and is covered by the exhaustive `when` of the mapping instead.
 *
 * @since Issue #1304 (Goal 6 SP6)
 */
class FailedReservationKindTest {
	private val reverseFailure =
		PathReservationService.GeometricFailure(GeometricReason.REAR_FACING_START, 0, null, emptyList(), "reverse")

	@Test
	fun `every route request refusal has its kind and a reservation is no failure`() {
		val expected =
			mapOf(
				RouteRequestResult.NoRouteExists("A", "B") to FailedReservationKind.NO_ROUTE,
				// Issue #1464: an over-budget search counts as no route, so the counts stay equal.
				RouteRequestResult.RouteSearchInconclusive(
					"A",
					"B",
					Denial.Plain(DenialCode.ROUTE_SEARCH_INCONCLUSIVE, "over budget")
				) to FailedReservationKind.NO_ROUTE,
				RouteRequestResult.UnresolvedEndpoint("X") to FailedReservationKind.UNRESOLVED_ENDPOINT,
				RouteRequestResult.AllPathsBlocked(2) to FailedReservationKind.ALL_PATHS_BLOCKED,
				RouteRequestResult.Conflict("k1", "T2") to FailedReservationKind.CONFLICT,
				RouteRequestResult.OriginNotContiguous("S1", "gap") to FailedReservationKind.ORIGIN_NOT_CONTIGUOUS,
				RouteRequestResult.GeometricallyImpossible("reverse") to FailedReservationKind.GEOMETRICALLY_IMPOSSIBLE,
				RouteRequestResult.DivergesFromHeldRoute("S2", "other") to FailedReservationKind.DIVERGES_FROM_HELD_ROUTE,
				RouteRequestResult.UnknownTrain("T9") to FailedReservationKind.UNKNOWN_TRAIN,
				// Issue #1465: a stale plan refused at the drain.
				RouteRequestResult.PreconditionChanged(
					"T1",
					"S1",
					"S2",
					7L,
					9L,
					Denial.PreconditionChanged(
						DenialCode.PRECONDITION_CHANGED,
						"changed",
						conflictAt = ConflictElement(ConflictKind.SECTION, "(1,1)-(2,1)"),
						n = 7L,
						d = 9L
					)
				) to FailedReservationKind.PRECONDITION_CHANGED
			)

		expected.forEach { (result, kind) ->
			assertThat(FailedReservationKind.of(result), name = result::class.simpleName).isEqualTo(kind)
		}
		assertThat(FailedReservationKind.of(RouteRequestResult.Reserved("T1", 3))).isNull()
	}

	@Test
	fun `every kernel refusal has its kind and a success is no failure`() {
		val expected =
			mapOf(
				ReservationResult.NoPathExists() to FailedReservationKind.NO_ROUTE,
				ReservationResult.RouteSearchInconclusive(1, 1, emptyList()) to FailedReservationKind.NO_ROUTE,
				ReservationResult.AllPathsBlocked(1) to FailedReservationKind.ALL_PATHS_BLOCKED,
				ReservationResult.NonContiguousStart("S1", "gap") to FailedReservationKind.ORIGIN_NOT_CONTIGUOUS,
				ReservationResult.GeometricallyImpossible("reverse", reverseFailure) to
					FailedReservationKind.GEOMETRICALLY_IMPOSSIBLE,
				ReservationResult.DivergesFromHeldRoute("S2", "other") to FailedReservationKind.DIVERGES_FROM_HELD_ROUTE,
				ReservationResult.PreconditionChanged(
					snapshotTick = 7L,
					drainTick = 9L,
					change = PreconditionChange(PreconditionChangeKind.ROUTE, "S1-S2"),
					reason = "changed"
				) to FailedReservationKind.PRECONDITION_CHANGED
			)

		expected.forEach { (result, kind) ->
			assertThat(FailedReservationKind.of(result), name = result::class.simpleName).isEqualTo(kind)
		}
		assertThat(FailedReservationKind.of(ReservationResult.Success(emptyList()))).isNull()
	}

	/** Issue #1464 deleted the facade's `CONDITION_FAILED` kind (#1463 Q2); no harness produced it since #1460. */
	@Test
	fun `the four-condition refusal kind is gone`() {
		assertThat(FailedReservationKind.entries.map { it.name }.contains("CONDITION_FAILED"), name = "CONDITION_FAILED")
			.isEqualTo(false)
	}
}
