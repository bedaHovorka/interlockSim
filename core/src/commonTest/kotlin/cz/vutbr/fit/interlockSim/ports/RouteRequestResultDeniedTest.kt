/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.9 (#1464): every refusal of the port is a RouteRequestResult.Denied with a typed denial.
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.Test

/**
 * The refusal subtypes of [RouteRequestResult] share the sealed [RouteRequestResult.Denied], so
 * `(result as? RouteRequestResult.Denied)?.denial` reads every refusal. A hand-built refusal (a test
 * double, a fake port) gets a denial built from its own fields; each subtype accepts only its own code.
 */
class RouteRequestResultDeniedTest {
	private fun denialOf(result: RouteRequestResult): Denial? = (result as? RouteRequestResult.Denied)?.denial

	@Test
	fun reservedIsNotADenial() {
		assertThat(denialOf(RouteRequestResult.Reserved("T1", 3))).isEqualTo(null)
	}

	@Test
	fun handBuiltRefusalsCarryADefaultDenialFromTheirFields() {
		assertThat(denialOf(RouteRequestResult.NoRouteExists("A", "B")))
			.isEqualTo(Denial.Plain(DenialCode.NO_ROUTE_EXISTS, "No path exists: A → B"))
		assertThat(denialOf(RouteRequestResult.UnresolvedEndpoint("X")))
			.isEqualTo(
				Denial.Plain(
					DenialCode.UNRESOLVED_ENDPOINT,
					"Unknown route endpoint: X",
					conflictAt = ConflictElement(ConflictKind.ENDPOINT, "X")
				)
			)
		assertThat(denialOf(RouteRequestResult.AllPathsBlocked(2)))
			.isEqualTo(Denial.Contention(DenialCode.ALL_PATHS_BLOCKED, "All paths blocked (attempts: 2)"))
		assertThat(denialOf(RouteRequestResult.Conflict("U7", "T2")))
			.isEqualTo(
				Denial.Contention(
					DenialCode.CONFLICT,
					"Block U7 occupied by train T2",
					blockedBy = listOf("T2"),
					conflictAt = ConflictElement(ConflictKind.BLOCK, "U7", holder = "T2")
				)
			)
		assertThat(denialOf(RouteRequestResult.OriginNotContiguous("A", "not here")))
			.isEqualTo(Denial.Plain(DenialCode.ORIGIN_NOT_CONTIGUOUS, "not here"))
		assertThat(denialOf(RouteRequestResult.DivergesFromHeldRoute("doB2", "diverges")))
			.isEqualTo(
				Denial.Plain(
					DenialCode.DIVERGES_FROM_HELD_ROUTE,
					"diverges",
					conflictAt = ConflictElement(ConflictKind.ROUTE_END, "doB2"),
					alternatives = listOf("doB2")
				)
			)
		assertThat(denialOf(RouteRequestResult.UnknownTrain("T9")))
			.isEqualTo(
				Denial.Plain(
					DenialCode.UNRESOLVED_TRAIN,
					"Unknown train 'T9': neither approved nor queued, nothing reserved"
				)
			)
	}

	@Test
	fun aHandBuiltGeometricRefusalIsUnclassified() {
		val denial = denialOf(RouteRequestResult.GeometricallyImpossible("faces away")) as Denial.Geometric

		assertThat(denial.code).isEqualTo(DenialCode.GEOMETRICALLY_IMPOSSIBLE)
		assertThat(denial.detail).isEqualTo("faces away")
		assertThat(denial.reason, name = "geometric reason of a hand-built result").isEqualTo(null)
	}

	@Test
	fun eachSubtypeAcceptsOnlyItsOwnCode() {
		val wrong = Denial.Plain(DenialCode.UNRESOLVED_ENDPOINT, "x")
		assertFailure { RouteRequestResult.NoRouteExists("A", "B", wrong) }.isInstanceOf(IllegalArgumentException::class)
		assertFailure { RouteRequestResult.RouteSearchInconclusive("A", "B", wrong) }
			.isInstanceOf(IllegalArgumentException::class)
		assertFailure { RouteRequestResult.OriginNotContiguous("A", "x", wrong) }
			.isInstanceOf(IllegalArgumentException::class)
		assertFailure { RouteRequestResult.DivergesFromHeldRoute("A", "x", wrong) }
			.isInstanceOf(IllegalArgumentException::class)
		assertFailure { RouteRequestResult.UnknownTrain("T", wrong) }.isInstanceOf(IllegalArgumentException::class)
		assertFailure { RouteRequestResult.UnresolvedEndpoint("A", Denial.Plain(DenialCode.NO_ROUTE_EXISTS, "x")) }
			.isInstanceOf(IllegalArgumentException::class)
		assertFailure { RouteRequestResult.AllPathsBlocked(1, Denial.Contention(DenialCode.CONFLICT, "x")) }
			.isInstanceOf(IllegalArgumentException::class)
		assertFailure { RouteRequestResult.Conflict("U", "T", Denial.Contention(DenialCode.ALL_PATHS_BLOCKED, "x")) }
			.isInstanceOf(IllegalArgumentException::class)
	}
}
