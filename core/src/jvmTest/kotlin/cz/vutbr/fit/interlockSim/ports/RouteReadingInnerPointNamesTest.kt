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
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationServiceTestBase
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * [RouteReading.innerPointNames] on `vyhybna.xml` (Issue #1483): the named points between two consecutive blocks
 * a live route holds, which the far-side rule of `hold_train` reads as "still ahead of the train's tail".
 */
@DisplayName("Issue #1483 — a route reading names the points between its held blocks")
class RouteReadingInnerPointNamesTest : PathReservationServiceTestBase() {
	@Test
	fun `a route from the InOut B to doA1 names zB and its switches between its blocks but not its ends`() {
		val blocks =
			assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("B"), findSemaphoreByName("doA1")))
				.reservedBlocks
		val perception = DefaultNetworkPerceptionPort(env = simulationContext, activeTrains = { emptyList() })

		val reading = perception.captureSnapshot().routes.single { it.trainId == TRAIN }

		assertThat(reading.innerPointNames.size, name = "one point between each pair of blocks")
			.isEqualTo(blocks.size - 1)
		assertThat(reading.innerPointNames).contains("zB")
		assertThat(reading.innerPointNames).doesNotContain("B")
		assertThat(reading.innerPointNames).doesNotContain("doA1")
	}

	private companion object {
		const val TRAIN = "T-inner"
	}
}
