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

	/**
	 * The `NONE` marks (the stub the marks-less wirings reach): every writer is a no-op, every read is false, and the
	 * drain stamp is accepted without effect (Issue #1615 review: this stub is the one executable of
	 * [HeldSignalMarks] the suite never touched).
	 */
	@Test
	fun `NONE marks nothing and holds no emergency latch`() {
		val semaphore = mockk<DynamicRailSemaphore>(relaxed = true)
		val marks = HeldSignalMarks.NONE

		marks.markHeldSignal(semaphore)
		marks.unmarkHeldSignal(semaphore)
		marks.markEmergencyStopped(semaphore, 1L)
		marks.liftEmergencyStop(semaphore)
		marks.clearEmergencyStops()

		assertThat(marks.isHeldSignal(semaphore)).isFalse()
		assertThat(marks.isEmergencyStopped(semaphore)).isFalse()
		assertThat(marks.isEmergencyStopSetAt(semaphore, 1L)).isFalse()
		assertThat(marks.proceedSuppressedDuringHold(semaphore)).isFalse()
		assertThat(marks.isProceedWithheld(semaphore)).isFalse()
	}
}
