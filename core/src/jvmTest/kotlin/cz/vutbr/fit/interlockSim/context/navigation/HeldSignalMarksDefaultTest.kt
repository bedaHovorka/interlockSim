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
import assertk.assertions.isFalse
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * N5 of the #1610 review: [RoutingServices.getHeldSignalMarks] over a reservation service that keeps no marks (a
 * test double) gates nothing, like `DefaultNetworkActuatorPort`, instead of throwing a `ClassCastException` at the
 * proceed writers that ask it.
 */
class HeldSignalMarksDefaultTest {
	private val routing =
		object : RoutingServices {
			override fun getTopologyNavigator(): TopologyNavigator = mockk(relaxed = true)

			override fun getPathReservationService(): PathReservationService = mockk(relaxed = true)

			override fun getReservationTargetQuery(): ReservationTargetQuery = mockk(relaxed = true)

			override fun getExpiryClocks(): ExpiryClocks = ExpiryClocks()

			override fun getTrainNavigationService(): TrainNavigationService = mockk(relaxed = true)
		}

	@Test
	fun `a reservation service without marks marks nothing and never reads a signal as held`() {
		val semaphore = mockk<DynamicRailSemaphore>(relaxed = true)
		val marks = routing.getHeldSignalMarks()

		marks.markHeldSignal(semaphore)

		assertThat(marks.isHeldSignal(semaphore)).isFalse()
		assertThat(marks.proceedSuppressedDuringHold(semaphore)).isFalse()
	}
}
