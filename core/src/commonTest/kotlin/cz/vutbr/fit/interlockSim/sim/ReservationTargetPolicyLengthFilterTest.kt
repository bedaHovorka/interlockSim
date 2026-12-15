/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Issue #1640: the usable length as a hard filter of ReservationTargetPolicy.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.testutil.inOutCandidate
import cz.vutbr.fit.interlockSim.testutil.semaphoreCandidate
import kotlin.test.Test

/**
 * A signal candidate in [BlockInputObservation.tooShortVia] leads onto a station track shorter than the train
 * (traffic-simulation-expert ruling on #1640, fork B): [ReservationTargetPolicy] drops it before every step, so it is
 * never picked, never preferred and never waited for. An empty set changes no pick.
 */
class ReservationTargetPolicyLengthFilterTest {
	private companion object {
		const val DESTINATION: String = "B"
	}

	@Test
	fun `a too-short track is never picked by the fixed order`() {
		val candidates = listOf(semaphoreCandidate("S1", true), semaphoreCandidate("S2", true))

		assertThat(ReservationTargetPolicy.pick(candidates, tooShortVia = setOf("S1")))
			.isEqualTo(semaphoreCandidate("S2", true))
	}

	@Test
	fun `a too-short planned track is not taken and the next usable track is`() {
		val candidates = listOf(semaphoreCandidate("S1", true), semaphoreCandidate("S2", true))

		val pick =
			ReservationTargetPolicy.pick(
				candidates,
				destinationName = DESTINATION,
				destinationReachableVia = setOf("S1", "S2"),
				plannedVia = setOf("S1"),
				tooShortVia = setOf("S1")
			)
		assertThat(pick).isEqualTo(semaphoreCandidate("S2", true))
	}

	@Test
	fun `a too-short track toward the own exit is not preferred`() {
		val candidates = listOf(semaphoreCandidate("S0", true), semaphoreCandidate("S1", true))

		val pick =
			ReservationTargetPolicy.pick(
				candidates,
				destinationName = DESTINATION,
				destinationReachableVia = setOf("S1"),
				tooShortVia = setOf("S1")
			)
		assertThat(pick, name = "step 3 skips S1; the fixed order picks S0").isEqualTo(semaphoreCandidate("S0", true))
	}

	@Test
	fun `a planned train does not wait for a too-short reaching track and gets a usable one`() {
		// S1 is the only track that reaches the own exit, but it is too short; S0 is free and usable.
		val candidates = listOf(semaphoreCandidate("S0", true), semaphoreCandidate("S1", false))

		val pick =
			ReservationTargetPolicy.pick(
				candidates,
				destinationName = DESTINATION,
				destinationReachableVia = setOf("S1"),
				plannedVia = setOf("S1"),
				tooShortVia = setOf("S1")
			)
		assertThat(pick, name = "step 3b must not hold out for a track it can never use")
			.isEqualTo(semaphoreCandidate("S0", true))
		val input = observation(candidates, reachable = setOf("S1"), planned = setOf("S1"), tooShort = setOf("S1"))
		assertThat(ReservationTargetPolicy.isHoldingOutForReachingTrack(input)).isFalse()
	}

	@Test
	fun `a planned train whose planned track is too short waits for the usable reaching track`() {
		// S1 is the planned and reaching track but too short; S2 is usable and reaching but busy; S0 is free and
		// usable but does not reach the exit. The pick waits (Issue #1640 review round): falling back to S0 would
		// put a timetabled train on a track that cannot reach its own exit (Issue #1655), and S1 is never taken.
		val candidates =
			listOf(semaphoreCandidate("S0", true), semaphoreCandidate("S1", false), semaphoreCandidate("S2", false))

		val pick =
			ReservationTargetPolicy.pick(
				candidates,
				destinationName = DESTINATION,
				destinationReachableVia = setOf("S1", "S2"),
				plannedVia = setOf("S1"),
				tooShortVia = setOf("S1")
			)
		assertThat(pick, name = "waits for the busy usable reaching track S2").isNull()

		val input = observation(candidates, reachable = setOf("S1", "S2"), planned = setOf("S1"), tooShort = setOf("S1"))
		assertThat(ReservationTargetPolicy.isHoldingOutForReachingTrack(input), name = "holds out for S2").isTrue()
	}

	@Test
	fun `when every track is too short nothing is picked`() {
		val candidates = listOf(semaphoreCandidate("S1", true), semaphoreCandidate("S2", true))

		assertThat(ReservationTargetPolicy.pick(candidates, tooShortVia = setOf("S1", "S2"))).isNull()
	}

	@Test
	fun `an InOut is never dropped by the length filter`() {
		val candidates = listOf(inOutCandidate(DESTINATION, true))

		assertThat(ReservationTargetPolicy.pick(candidates, DESTINATION, tooShortVia = setOf(DESTINATION)))
			.isEqualTo(inOutCandidate(DESTINATION, true))
	}

	@Test
	fun `the eligible target of an observation skips a too-short track`() {
		val candidates = listOf(semaphoreCandidate("S1", true), semaphoreCandidate("S2", true))
		val input = observation(candidates, tooShort = setOf("S1"))

		assertThat(ReservationTargetPolicy.eligibleTarget(input)).isEqualTo("S2")
	}

	@Test
	fun `an empty filter gives the pick without a filter`() {
		val candidates = listOf(semaphoreCandidate("S1", true), semaphoreCandidate("S2", false), inOutCandidate("A", true))

		assertThat(ReservationTargetPolicy.pick(candidates, DESTINATION, null, setOf("S2"), setOf("S2"), emptySet()))
			.isEqualTo(ReservationTargetPolicy.pick(candidates, DESTINATION, null, setOf("S2"), setOf("S2")))
	}

	private fun observation(
		candidates: List<CandidateTarget>,
		reachable: Set<String> = emptySet(),
		planned: Set<String> = emptySet(),
		tooShort: Set<String>
	) = BlockInputObservation(
		blockId = "kA",
		towardSemaphoreName = "zA",
		state = TrackFacility.State.OCCUPIED,
		ownerTrainId = "T1",
		isApproachingThisInput = true,
		pathSetUpTowardThisInput = false,
		pathAlreadyExtendedBeyond = false,
		candidateTargets = candidates,
		destinationName = DESTINATION,
		destinationReachableVia = reachable,
		plannedVia = planned,
		tooShortVia = tooShort
	)
}
