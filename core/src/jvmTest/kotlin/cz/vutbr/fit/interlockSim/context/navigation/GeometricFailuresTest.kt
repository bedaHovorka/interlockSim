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

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.ports.denial.GeometricReason
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Pins [recordGeometricFailureOnce], the shared geometric-failure recorder (Issue #1210, SP12.9):
 * the first recorded reason wins (Issue #903) and every recorded hit increments the count
 * (Issue #937). Since Issue #1464 a geometric failure is recorded only as a classified
 * [PathReservationService.GeometricFailure], whose detail is the reason, so `first.detail == reason`
 * holds by construction; [recordDivergentFailureOnce] records the text-only divergent failures.
 *
 * @since Issue #1210
 */
@DisplayName("Geometric failure recorder (Issue #1210)")
class GeometricFailuresTest {
	private fun failure(detail: String): PathReservationService.GeometricFailure =
		PathReservationService.GeometricFailure(GeometricReason.REAR_FACING_END, 0, null, emptyList(), detail)

	@Test
	fun `the first reason wins and every recorded failure increments the count`() {
		val first = failure("switch locked in another position")
		var failures = recordGeometricFailureOnce(GeometricFailures(), first)
		failures = recordGeometricFailureOnce(failures, failure("route end faces away"))
		failures = recordGeometricFailureOnce(failures, failure("route end faces away"))

		assertThat(failures)
			.isEqualTo(GeometricFailures(reason = "switch locked in another position", count = 3, first = first))
	}

	@Test
	fun `the first failure is classified with the reason as its detail, also across a fold`() {
		val start = recordGeometricFailureOnce(GeometricFailures(), failure("start faces away"))
		val end = recordGeometricFailureOnce(GeometricFailures(), failure("end faces away"))

		val folded = GeometricFailures() + end + start

		assertThat(folded.first?.detail, name = "first.detail").isEqualTo(folded.reason)
		assertThat(folded.reason).isEqualTo("end faces away")
		assertThat(folded.count).isEqualTo(2)
	}

	@Test
	fun `a divergent failure records its text without a classification`() {
		var failures = recordDivergentFailureOnce(GeometricFailures(), "does not continue the held route")
		failures = recordDivergentFailureOnce(failures, "another divergence")

		assertThat(failures.reason).isEqualTo("does not continue the held route")
		assertThat(failures.count).isEqualTo(2)
		assertThat(failures.first, name = "a divergence has no geometric reason").isNull()
	}
}
