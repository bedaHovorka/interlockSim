/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.9 (#1464): machine-readable screen reasons (1B-SP12.9).
 */
package cz.vutbr.fit.interlockSim.ports.denial

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.context.navigation.DEFAULT_MAX_PATH_DEPTH
import cz.vutbr.fit.interlockSim.context.navigation.DefaultPathReservationService
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.toRouteRequestResult
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * Every [GeometricReason] reaches the port result as a [Denial.Geometric] with code
 * `GEOMETRICALLY_IMPOSSIBLE` (NEVER), and its `detail` is the reason text the port reported before Issue
 * #1464, byte for byte ([RouteRequestResult.GeometricallyImpossible.reason]).
 *
 * The two rear-facing reasons are asked through the port on vyhybna. The port resolves only InOut and
 * semaphore names, so a non-oriented endpoint (a switch) cannot be named through it: those two reasons go
 * through the kernel's `reservePath` and the port's own mapping. An unconfigurable switch is unreachable
 * through the public API since Issue #1385, so it takes the same route over the first switch-blind
 * candidate of the `doB1 -> doA2` shape of `Issue742RegressionTest`.
 */
class GeometricReasonDenialTest : DenialThroughPortTestBase() {
	/** What the denial of one reason must carry. */
	private data class Expected(
		val candidateIndex: Int?,
		val conflictAt: ConflictElement?,
		val alternatives: List<String>,
		val detailPrefix: String
	)

	private fun refusal(reason: GeometricReason): RouteRequestResult =
		when (reason) {
			GeometricReason.NON_ORIENTED_ORIGIN -> {
				service.reservePath("T1", findSwitchByName("vA"), inOutNamed("B")).toRouteRequestResult("T1", "vA", "B")
			}

			GeometricReason.NON_ORIENTED_END -> {
				service
					.reservePath("T1", findSemaphoreByName("zA"), findSwitchByName("vB"))
					.toRouteRequestResult("T1", "zA", "vB")
			}

			GeometricReason.REAR_FACING_START -> {
				port().requestRoute("T1", "doA1", "B")
			}

			GeometricReason.REAR_FACING_END -> {
				port().requestRoute("T1", "zA", "doA1")
			}

			GeometricReason.UNCONFIGURABLE_SWITCH -> {
				// The Issue742RegressionTest shape: the train holds zA -> doB1, then asks for doB1 -> doA2 over
				// its first switch-blind candidate only, which reserves doB1 -> vB and is refused at the vB
				// join. (The second candidate leaves doB1 from behind, and the screen's reason would win.)
				val doB1 = findSemaphoreByName("doB1")
				val doA2 = findSemaphoreByName("doA2")
				service.reservePath("T1", findSemaphoreByName("zA"), doB1)
				val firstCandidate = navigator.findAllTopologicalPaths(doB1, doA2, DEFAULT_MAX_PATH_DEPTH).first()
				(service as DefaultPathReservationService)
					.reservePath("T1", doB1, doA2, DEFAULT_MAX_PATH_DEPTH, lazyOf(listOf(firstCandidate)))
					.toRouteRequestResult("T1", "doB1", "doA2")
			}
		}

	private fun expected(reason: GeometricReason): Expected =
		when (reason) {
			GeometricReason.NON_ORIENTED_ORIGIN -> {
				Expected(null, ConflictElement(ConflictKind.SWITCH, "vA"), emptyList(), "Route origin 'vA' is not an oriented")
			}

			GeometricReason.NON_ORIENTED_END -> {
				Expected(null, ConflictElement(ConflictKind.SWITCH, "vB"), emptyList(), "Route end 'vB' is not an oriented")
			}

			GeometricReason.REAR_FACING_START -> {
				Expected(0, ConflictElement(ConflictKind.SIGNAL, "doA1"), listOf("A"), "Route origin 'doA1' faces away")
			}

			GeometricReason.REAR_FACING_END -> {
				Expected(
					0,
					ConflictElement(ConflictKind.SIGNAL, "doA1"),
					listOf("doB1", "doB2"),
					"Route end 'doA1' faces away"
				)
			}

			GeometricReason.UNCONFIGURABLE_SWITCH -> {
				Expected(0, conflictAt = null, alternatives = emptyList(), "Switch along candidate 0 could not be configured")
			}
		}

	@ParameterizedTest(name = "{0}")
	@EnumSource(GeometricReason::class)
	fun eachGeometricReasonIsATypedDenial(reason: GeometricReason) {
		val result = refusal(reason)

		assertThat(result).isInstanceOf(RouteRequestResult.GeometricallyImpossible::class)
		val denial = denialOf(result) as Denial.Geometric
		val expected = expected(reason)
		assertThat(denial.code).isEqualTo(DenialCode.GEOMETRICALLY_IMPOSSIBLE)
		assertThat(denial.denialClass).isEqualTo(DenialClass.NEVER)
		assertThat(denial.reason, name = "geometric reason of: ${denial.detail}").isEqualTo(reason)
		assertThat(denial.candidateIndex, name = "candidate").isEqualTo(expected.candidateIndex)
		assertThat(denial.conflictAt, name = "conflictAt").isEqualTo(expected.conflictAt)
		assertThat(denial.alternatives, name = "alternatives").isEqualTo(expected.alternatives)
		assertThat(denial.detail, name = "detail is today's reason text")
			.isEqualTo((result as RouteRequestResult.GeometricallyImpossible).reason)
		assertThat(denial.detail).startsWith(expected.detailPrefix)
	}
}
