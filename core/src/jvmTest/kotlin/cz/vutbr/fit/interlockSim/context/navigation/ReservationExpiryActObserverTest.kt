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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import org.junit.jupiter.api.Test
import kotlin.coroutines.cancellation.CancellationException

/**
 * The expiry act observer seam (Issue #1622, ruling F1 option A): one call per counted act of rows C1-C3, with
 * the train, the row and the simulated time, made right after the counter; no call where no act is counted; an
 * observer that throws a plain failure changes nothing in the run; kDisco's process control passes.
 *
 * The C2 cases (a stalled tail, a refused release) live in [ReservationExpiryOccupyingTrainTest], beside their
 * scenarios.
 */
class ReservationExpiryActObserverTest : ReservationExpiryTestBase() {
	private fun entrySemaphoreOf(blocks: List<DynamicTrackBlock>): DynamicRailSemaphore =
		(blocks.first().reservedFrom as DynamicInOut).inSemaphore

	@Test
	fun `a deferred holding expiry reports one C1 act at its first call, not again at completion`() {
		val acts = observeExpiryActs()

		atSimTimes(
			0.0 to { assertReservationSuccess(service.reservePath("train1", inOut1, inOut2)) },
			TTL to { service.expireStaleReservations() },
			PAST_TTL to { service.expireStaleReservations() },
			(PAST_TTL + 1.0) to { service.expireStaleReservations() }
		)

		assertThat(acts).containsExactly(ObservedExpiryAct("train1", ExpiryActRow.WHOLE_HOLDING, TTL))
		// The counters are the ones the same scenario gives with no observer (ReservationExpiryTest).
		assertThat(service.wholeHoldingExpiryActs).isEqualTo(1)
		assertThat(expiry.expiredHoldingCount).isEqualTo(1)
	}

	@Test
	fun `an expiry at the top of another train's request reports a C3 act`() {
		val acts = observeExpiryActs()

		atSimTimes(
			0.0 to {
				val blocks = assertReservationSuccess(service.reservePath("train1", inOut1, inOut2)).reservedBlocks
				entrySemaphoreOf(blocks).signal = Signal.STOP
			},
			TTL to { assertReservationSuccess(service.reservePath("train2", inOut1, inOut2)) }
		)

		assertThat(acts).containsExactly(ObservedExpiryAct("train1", ExpiryActRow.ON_REQUEST, TTL))
		assertThat(service.requestExpiryActs).isEqualTo(1)
	}

	@Test
	fun `a holding below the TTL reports no act`() {
		val acts = observeExpiryActs()

		atSimTimes(
			0.0 to { assertReservationSuccess(service.reservePath("train1", inOut1, inOut2)) },
			BELOW_TTL to { service.expireStaleReservations() }
		)

		assertThat(acts).isEmpty()
	}

	@Test
	fun `a throwing observer changes no counter and no announced expiry`() {
		expiryActObservers.install { _, _, _ -> throw IllegalStateException("observer failure") }

		atSimTimes(
			0.0 to { assertReservationSuccess(service.reservePath("train1", inOut1, inOut2)) },
			TTL to { service.expireStaleReservations() },
			PAST_TTL to { service.expireStaleReservations() },
			(PAST_TTL + 1.0) to { service.expireStaleReservations() }
		)

		assertThat(service.wholeHoldingExpiryActs).isEqualTo(1)
		assertThat(expiry.expiredHoldingCount).isEqualTo(1)
		assertThat(expiredEvents()).hasSize(1)
	}

	@Test
	fun `a cancellation thrown by the observer is not contained`() {
		expiryActObservers.install { _, _, _ -> throw CancellationException("process control") }

		assertFailure {
			atSimTimes(
				0.0 to { assertReservationSuccess(service.reservePath("train1", inOut1, inOut2)) },
				TTL to { service.expireStaleReservations() }
			)
		}.isInstanceOf<CancellationException>()
	}

	@Test
	fun `the slot takes one observer, and the same one again, but never a second`() {
		val observer = ExpiryActObserver { _, _, _ -> }
		expiryActObservers.install(observer)
		expiryActObservers.install(observer)

		assertFailure { expiryActObservers.install { _, _, _ -> } }
			.isInstanceOf<IllegalStateException>()
			.messageContains("already")
	}

	@Test
	fun `once the run counted an act, the slot refuses a first observer`() {
		atSimTimes(
			0.0 to { assertReservationSuccess(service.reservePath("train1", inOut1, inOut2)) },
			TTL to { service.expireStaleReservations() }
		)
		assertThat(service.wholeHoldingExpiryActs).isEqualTo(1)

		assertFailure { expiryActObservers.install { _, _, _ -> } }
			.isInstanceOf<IllegalStateException>()
			.messageContains("run")
	}
}
