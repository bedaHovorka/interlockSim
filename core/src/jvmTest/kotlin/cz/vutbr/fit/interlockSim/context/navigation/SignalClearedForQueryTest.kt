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
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import org.junit.jupiter.api.Test

/**
 * [PathReservationService.signalClearedFor] (Issue #1469, ruling R2.3): the ledger's owner of a
 * semaphore, but only while the semaphore shows an allowing aspect. The ledger itself never leaves the
 * kernel; this per-semaphore read is the only view of it.
 */
class SignalClearedForQueryTest : PathReservationServiceTestBase() {
	private fun lit(name: String): DynamicRailSemaphore = findSemaphoreByName(name).also { it.signal = Signal.S80 }

	@Test
	fun anAllowingRecordedSemaphoreNamesItsTrain() {
		val zA = lit("zA")
		service.recordExternalClearedSemaphore("t1", zA)

		assertThat(service.signalClearedFor(zA)).isEqualTo("t1")
	}

	@Test
	fun aSemaphoreResetToStopNamesNoTrain() {
		val zA = lit("zA")
		service.recordExternalClearedSemaphore("t1", zA)

		zA.signal = Signal.STOP

		assertThat(service.signalClearedFor(zA)).isNull()
	}

	@Test
	fun aSemaphoreReClearedForAnotherTrainNamesTheNewOwner() {
		val zA = lit("zA")
		service.recordExternalClearedSemaphore("t1", zA)
		service.recordExternalClearedSemaphore("t2", zA)

		assertThat(service.signalClearedFor(zA)).isEqualTo("t2")
	}

	@Test
	fun anUnrecordedProceedAspectNamesNoTrain() {
		val zA = lit("zA")

		assertThat(service.signalClearedFor(zA)).isNull()
	}
}
