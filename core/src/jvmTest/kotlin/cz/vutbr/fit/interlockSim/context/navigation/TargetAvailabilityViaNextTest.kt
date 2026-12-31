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
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.koin.core.component.get

/**
 * A target is available only over a route that leaves through the forward section (`next`) of the start and ends facing
 * the train (Issue #1922).
 *
 * The layout is a ring that trains enter at `A` and leave at `B`. The track S-T leaves `S` in its forward direction.
 * The way back round the ring (S-W-M-V-T) leaves `S` at its rear, so no route can be set over it. It also reaches `T`
 * from behind. When S-T is taken, only that second way is free. A train that stands at `S` owns the first part of it.
 *
 * ```
 *   A --- H> --- W --- S> --- T> --- V --- B
 *               /                     \
 *               \--------- <M --------/
 * ```
 */
@DisplayName("Target availability only through the forward section (Issue #1922)")
class TargetAvailabilityViaNextTest : PathReservationServiceTestBase() {
	override fun loadTestContext(): DefaultSimulationContext = CommonTestFixtures.parseSimulationContext(RING_XML, get())

	private val start get() = findSemaphoreByName("S")

	/** Target name to availability, as the dispatcher sees the candidates from S. */
	private fun candidates(ownerTrainId: String? = null): List<Pair<String?, Boolean>> =
		simulationContext
			.getRoutingServices()
			.getReservationTargetQuery()
			.findReservationTargetCandidates(start, ownerTrainId)
			.map { separatorNameOf(it.separator) to it.available }

	private fun anyNextAvailable(): Boolean {
		val location = simulationContext.getRailWayNetGrid().getLocation(start)!!
		val next = simulationContext.getGraph().assignedEdges(location)[Cell.Segment.F]
		return service.isPathToAnyNextSemaphoreAvailable(start, next)
	}

	/** Gives the track S-T to [trainId], the way a live route holds it. */
	private fun holdForwardTrack(trainId: String) {
		assertThat(service.reservePath(trainId, start, findSemaphoreByName("T")))
			.isInstanceOf(PathReservationService.ReservationResult.Success::class)
	}

	@Test
	fun `a free forward track makes the target available`() {
		assertThat(candidates()).containsExactly("T" to true)
		assertThat(anyNextAvailable()).isTrue()
	}

	@Test
	fun `a free way at the rear of the start does not make the target available`() {
		holdForwardTrack("Train #1")

		assertThat(candidates(), name = "candidates over the free rear way").containsExactly("T" to false)
		assertThat(service.findNextReservationTarget(start), name = "the next target over the free rear way").isNull()
		assertThat(anyNextAvailable(), name = "the probe over the free rear way").isFalse()
	}

	@Test
	fun `the forward track counts as available for its owner only`() {
		holdForwardTrack("Train #1")

		assertThat(candidates("Train #1"), name = "candidates for the owner").containsExactly("T" to true)
		assertThat(candidates("Train #2"), name = "candidates for the other train").containsExactly("T" to false)
		assertThat(
			service.findNextReservationTarget(start, "Train #1")?.let { separatorNameOf(it) },
			name = "the next target for the owner"
		).isEqualTo("T")
	}

	@Test
	fun `a train that came from the entry to the start gets no target behind an occupied track`() {
		holdForwardTrack("Train #1")
		assertThat(service.reservePath("Train #2", findSemaphoreByName("H"), start))
			.isInstanceOf(PathReservationService.ReservationResult.Success::class)

		assertThat(candidates("Train #2"), name = "candidates behind the occupied track").containsExactly("T" to false)
		assertThat(service.findNextReservationTarget(start, "Train #2"), name = "the next target behind the occupied track")
			.isNull()
	}

	@Test
	fun `the reservation refuses the target that the query reports as not available`() {
		holdForwardTrack("Train #1")

		assertThat(service.reservePathToAnyNextSemaphore("Train #2", start))
			.isInstanceOf(PathReservationService.ReservationResult.AllPathsBlocked::class)
	}

	private companion object {
		private fun track(
			from: String,
			to: String,
			segments: String
		): String = """<SimpleTrackBlock $from $to $segments length="100.0" maxSpeedfrom="24.0" maxSpeedto="24.0"/>"""

		val RING_XML =
			"""
			<?xml version="1.0"?>
			<!DOCTYPE net>
			<net X="40" Y="30">
			<InOut X="3" Y="8" SpatialType="HORIZONTAL" orientation="false" name="A"/>
			<RailSemaphore X="7" Y="8" SpatialType="HORIZONTAL" orientation="false" name="H"/>
			<RailSwitch X="11" Y="8" SpatialType="HORIZONTAL" Type="SIMPLE_LEFT_TRUE" name="W"/>
			<RailSemaphore X="15" Y="8" SpatialType="HORIZONTAL" orientation="false" name="S"/>
			<RailSemaphore X="21" Y="8" SpatialType="HORIZONTAL" orientation="false" name="T"/>
			<RailSwitch X="25" Y="8" SpatialType="HORIZONTAL" Type="SIMPLE_RIGHT_FALSE" name="V"/>
			<InOut X="33" Y="8" SpatialType="HORIZONTAL" orientation="true" name="B"/>
			<RailSemaphore X="18" Y="14" SpatialType="HORIZONTAL" orientation="true" name="M"/>
			${track("""fromX="3" fromY="8"""", """toX="7" toY="8"""", """fromSegment="F" toSegment="A"""")}
			${track("""fromX="7" fromY="8"""", """toX="11" toY="8"""", """fromSegment="F" toSegment="A"""")}
			${track("""fromX="11" fromY="8"""", """toX="15" toY="8"""", """fromSegment="F" toSegment="A"""")}
			${track("""fromX="15" fromY="8"""", """toX="21" toY="8"""", """fromSegment="F" toSegment="A"""")}
			${track("""fromX="21" fromY="8"""", """toX="25" toY="8"""", """fromSegment="F" toSegment="A"""")}
			${track("""fromX="25" fromY="8"""", """toX="33" toY="8"""", """fromSegment="F" toSegment="A"""")}
			${track("""fromX="25" fromY="8"""", """toX="18" toY="14"""", """fromSegment="G" toSegment="F"""")}
			${track("""fromX="18" fromY="14"""", """toX="11" toY="8"""", """fromSegment="A" toSegment="D"""")}
			</net>
			""".trimIndent()
	}
}
