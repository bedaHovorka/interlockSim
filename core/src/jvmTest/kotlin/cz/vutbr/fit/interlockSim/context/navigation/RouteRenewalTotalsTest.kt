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
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * The run figures of the route renewals (Issue #1589 row (b)), kept by the route records ([RouteStore]):
 *
 * - [RouteRenewalTotals.routeRenewals], every renewal of the run;
 * - [RouteRenewalTotals.maxRenewalsOfOneRoute], the largest number for one route;
 * - [RouteRenewalTotals.longestRenewedRouteUnenteredSeconds], the longest time a renewed route stayed set while its
 *   train had not entered it, seen at each of its renewals, when it is freed, and for a live route at the time the
 *   totals are read. A route never renewed adds nothing: no renewal, no figure (the control arms renew nothing).
 */
class RouteRenewalTotalsTest {
	private var now = 0.0
	private val store = RouteStore { now }

	private fun block(occupied: Boolean = false): DynamicTrackBlock =
		mockk(relaxed = true) {
			every { occupant } returns null
			every { getState() } returns if (occupied) TrackFacility.State.OCCUPIED else TrackFacility.State.RESERVED
		}

	private fun open(
		trainId: String,
		vararg blocks: DynamicTrackBlock
	): Long = store.open(trainId, mockk(relaxed = true), mockk(relaxed = true), blocks.toList(), now)

	private fun at(
		time: Double,
		action: () -> Unit
	) {
		now = time
		action()
	}

	@Test
	fun `a run without a renewal has zero figures`() {
		at(5.0) { open(TRAIN, block()) }

		assertThat(store.renewalTotals(liveRoutesAt = 500.0)).isEqualTo(RouteRenewalTotals.NONE)
	}

	@Test
	fun `renewals are counted per run and per route`() {
		val first = open(TRAIN, block())
		val second = open(OTHER, block())
		repeat(3) { store.renew(first) }
		store.renew(second)

		val totals = store.renewalTotals(liveRoutesAt = null)
		assertThat(totals.routeRenewals, name = "renewals per run").isEqualTo(4)
		assertThat(totals.maxRenewalsOfOneRoute, name = "largest number for one route").isEqualTo(3)
	}

	@Test
	fun `a renewed route that its train never entered counts its age at its renewals and at the read`() {
		at(SET_AT) { open(TRAIN, block()) }
		at(SET_AT + 40.0) { store.renew(1L) }

		assertThat(store.renewalTotals(liveRoutesAt = null).longestRenewedRouteUnenteredSeconds, name = "at renewal")
			.isEqualTo(40.0)
		assertThat(store.renewalTotals(liveRoutesAt = SET_AT + 90.0).longestRenewedRouteUnenteredSeconds, name = "live")
			.isEqualTo(90.0)
	}

	@Test
	fun `a renewed route freed before it was entered keeps its age at the freeing`() {
		val only = block()
		at(SET_AT) { open(TRAIN, only) }
		at(SET_AT + 10.0) { store.renew(1L) }
		at(SET_AT + 70.0) { store.onBlockReleased(only) }

		assertThat(store.renewalTotals(liveRoutesAt = SET_AT + 500.0).longestRenewedRouteUnenteredSeconds)
			.isEqualTo(70.0)
	}

	@Test
	fun `a renewed route of a removed train and of a cleared store keep their age at the removal`() {
		at(SET_AT) {
			open(TRAIN, block())
			open(OTHER, block())
		}
		at(SET_AT + 10.0) {
			store.renew(1L)
			store.renew(2L)
		}
		at(SET_AT + 30.0) { store.onTrainRemoved(TRAIN) }
		at(SET_AT + 50.0) { store.clear() }

		assertThat(store.renewalTotals(liveRoutesAt = SET_AT + 500.0).longestRenewedRouteUnenteredSeconds)
			.isEqualTo(50.0)
	}

	@Test
	fun `a renewal of an entered route adds no unentered time`() {
		at(SET_AT) { open(TRAIN, block(occupied = true)) }
		at(SET_AT + 40.0) { store.renew(1L) }

		val totals = store.renewalTotals(liveRoutesAt = SET_AT + 90.0)
		assertThat(totals.routeRenewals).isEqualTo(1)
		assertThat(totals.longestRenewedRouteUnenteredSeconds).isEqualTo(0.0)
	}

	@Test
	fun `a route never renewed adds no unentered time`() {
		at(SET_AT) { open(TRAIN, block()) }

		assertThat(store.renewalTotals(liveRoutesAt = SET_AT + 90.0).longestRenewedRouteUnenteredSeconds)
			.isEqualTo(0.0)
	}

	private companion object {
		const val TRAIN = "T1"
		const val OTHER = "T2"
		const val SET_AT = 20.0
	}
}
