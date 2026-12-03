/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.9 (#1464): the legal origins travel as alternatives.
 */
package cz.vutbr.fit.interlockSim.ports.denial

import assertk.assertThat
import assertk.assertions.endsWith
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import org.junit.jupiter.api.Test

/**
 * An origin that bounds none of the train's blocks is `ORIGIN_NOT_CONTIGUOUS` (REPLAN). The legal origins,
 * which until Issue #1464 existed only inside the reason text, are the denial's alternatives: sorted, and
 * equal to the list the text names.
 */
class OriginNotContiguousDenialTest : DenialThroughPortTestBase() {
	@Test
	fun theLegalOriginsAreTheAlternatives() {
		assertThat(port().requestRoute("T1", "zA", "doB1")).isInstanceOf(RouteRequestResult.Reserved::class)

		val result = port().requestRoute("T1", "zB", "doA1")

		assertThat(result).isInstanceOf(RouteRequestResult.OriginNotContiguous::class)
		val denial = denialOf(result)
		assertThat(denial.code).isEqualTo(DenialCode.ORIGIN_NOT_CONTIGUOUS)
		assertThat(denial.denialClass).isEqualTo(DenialClass.REPLAN)
		assertThat(denial.detail).isEqualTo((result as RouteRequestResult.OriginNotContiguous).reason)
		assertThat(denial.alternatives).isNotEmpty()
		assertThat(denial.alternatives, name = "sorted").isEqualTo(denial.alternatives.sorted())
		assertThat(denial.detail, name = "the text lists the same origins")
			.endsWith("Legal origins for this train are: ${denial.alternatives.joinToString(", ")}.")
	}
}
