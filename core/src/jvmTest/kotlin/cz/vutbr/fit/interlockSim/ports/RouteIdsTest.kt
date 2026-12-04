/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** [RouteIds] (Issue #1469, ruling R1 (c)): the kernel's `Long` route id is `R<n>` only at the port. */
class RouteIdsTest {
	@Test
	fun routeIdFormatIsRn() {
		assertThat(RouteIds.format(17L)).isEqualTo("R17")
		assertThat(RouteIds.parse("R17")).isEqualTo(17L)
		assertThat(RouteIds.parse(RouteIds.format(1L))).isEqualTo(1L)
	}

	@ParameterizedTest
	@ValueSource(strings = ["R0", "r1", "R01", "R", "", " ", "R-1", "17", "R1x", "R99999999999999999999"])
	fun malformedIdsParseToNull(id: String) {
		assertThat(RouteIds.parse(id)).isNull()
	}
}
