/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.11 (Issue #1675): the routes the stall deferral of a planned run reads.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.containsOnly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import kotlin.test.Test

/**
 * Pins the two route rules of [LoopStallDeferral] (Issue #1675, traffic-simulation-expert review):
 *
 * - a route with a busy block that has no attributed owner backs nothing, even when its other blockers progress
 *   ([LoopStallDeferral.routeBlockers]);
 * - a waiter's routes are only the targets the reservation policy can grant it now
 *   ([LoopStallDeferral.grantsTarget]): its own exit while the pick holds out for it (Issue #1299), a track
 *   that reaches its own exit while a planned train holds out for one (Issue #1655), else every candidate; never a
 *   track too short for the train (Issue #1976).
 */
class LoopStallDeferralTest {
	@Test
	fun routeWithAnUnattributedBusyBlockAndADwellingOwnerBacksNothing() {
		val blockers = LoopStallDeferral.routeBlockers(listOf(null, "Train #16"), emptyList())
		val graph = WaitForGraph().also { it.addRoute("Train #6", blockers) }

		assertThat(graph.backedWaiters(progressing = setOf("Train #16")), name = "backed waiters").isEmpty()
	}

	@Test
	fun routeOfAttributedBlocksAndSwitchClaimsNamesEveryOwner() {
		val blockers = LoopStallDeferral.routeBlockers(listOf("Train #16", "Train #16"), listOf("Train #3"))

		assertThat(blockers, name = "blockers").containsOnly("Train #16", "Train #3")
	}

	@Test
	fun waiterWithNoPublishedInputMayTakeEveryCandidate() {
		assertThat(LoopStallDeferral.grantsTarget(null, "S-1", SeparatorKind.SEMAPHORE), name = "no input")
			.isEqualTo(true)
	}

	@Test
	fun waiterHoldingOutForItsOwnExitTakesOnlyThatExit() {
		val input =
			input(
				listOf(inOut("N-Lib-1", false), inOut("N-Vys-1", true), signal("S-3", true)),
				destinationName = "N-Lib-1",
				destinationWaitSeconds = 10.0
			)

		assertThat(LoopStallDeferral.grantsTarget(input, "N-Lib-1", SeparatorKind.IN_OUT), name = "own exit")
			.isEqualTo(true)
		assertThat(LoopStallDeferral.grantsTarget(input, "N-Vys-1", SeparatorKind.IN_OUT), name = "other exit")
			.isEqualTo(false)
		assertThat(LoopStallDeferral.grantsTarget(input, "S-3", SeparatorKind.SEMAPHORE), name = "signal")
			.isEqualTo(false)
	}

	@Test
	fun plannedTrainHoldingOutForAReachingTrackTakesOnlyReachingTracks() {
		val input =
			input(
				listOf(signal("S-2", false), signal("S-5", false), signal("S-9", true)),
				destinationName = "N-Lib-2",
				destinationReachableVia = setOf("S-2", "S-5"),
				plannedVia = setOf("S-2")
			)

		assertThat(LoopStallDeferral.grantsTarget(input, "S-5", SeparatorKind.SEMAPHORE), name = "reaching")
			.isEqualTo(true)
		assertThat(LoopStallDeferral.grantsTarget(input, "S-9", SeparatorKind.SEMAPHORE), name = "not reaching")
			.isEqualTo(false)
	}

	@Test
	fun plannedTrainHoldingOutSkipsATooShortReachingTrack() {
		val input =
			input(
				listOf(signal("S-2", false), signal("S-5", false)),
				destinationName = "N-Lib-2",
				destinationReachableVia = setOf("S-2", "S-5"),
				plannedVia = setOf("S-2"),
				tooShortVia = setOf("S-2")
			)

		assertThat(LoopStallDeferral.grantsTarget(input, "S-2", SeparatorKind.SEMAPHORE), name = "too short")
			.isEqualTo(false)
		assertThat(LoopStallDeferral.grantsTarget(input, "S-5", SeparatorKind.SEMAPHORE), name = "usable")
			.isEqualTo(true)
	}

	@Test
	fun trackTooShortForTheTrainIsNeverATarget() {
		// Issue #1976: with no exit to hold out for, a track too short for the train still counted.
		val input = input(listOf(signal("S-2", false), signal("S-5", false)), tooShortVia = setOf("S-2"))

		val granted = listOf("S-2", "S-5").filter { LoopStallDeferral.grantsTarget(input, it, SeparatorKind.SEMAPHORE) }
		assertThat(granted, name = "targets that count").isEqualTo(listOf("S-5"))
	}

	@Test
	fun waiterPastItsOwnExitBoundMayTakeEveryCandidate() {
		val input =
			input(
				listOf(inOut("N-Lib-1", false), inOut("N-Vys-1", false)),
				destinationName = "N-Lib-1",
				destinationWaitSeconds = ReservationTargetPolicy.OWN_EXIT_WAIT_BOUND_SECONDS
			)

		assertThat(LoopStallDeferral.grantsTarget(input, "N-Vys-1", SeparatorKind.IN_OUT), name = "other exit")
			.isEqualTo(true)
	}

	@Test
	fun waiterInputIsTheOneItsTrainApproachesTheWaitSignalBy() {
		val behind = input(emptyList(), blockId = "k1", approaching = true)
		val beyond = input(emptyList(), blockId = "k2", approaching = false)
		val other = input(emptyList(), blockId = "k3", approaching = true, owner = "Train #2")

		assertThat(LoopStallDeferral.waiterInput(listOf(beyond, other, behind), "Train #1", "zB")?.blockId)
			.isEqualTo("k1")
		assertThat(LoopStallDeferral.waiterInput(listOf(behind), "Train #1", "zA"), name = "other signal").isNull()
	}

	private fun input(
		candidates: List<CandidateTarget>,
		destinationName: String? = null,
		destinationWaitSeconds: Double? = null,
		destinationReachableVia: Set<String> = emptySet(),
		plannedVia: Set<String> = emptySet(),
		tooShortVia: Set<String> = emptySet(),
		blockId: String = "k1",
		approaching: Boolean = true,
		owner: String = "Train #1"
	) = BlockInputObservation(
		blockId = blockId,
		towardSemaphoreName = "zB",
		state = TrackFacility.State.OCCUPIED,
		ownerTrainId = owner,
		isApproachingThisInput = approaching,
		pathSetUpTowardThisInput = false,
		pathAlreadyExtendedBeyond = false,
		candidateTargets = candidates,
		destinationName = destinationName,
		destinationWaitSeconds = destinationWaitSeconds,
		destinationReachableVia = destinationReachableVia,
		plannedVia = plannedVia,
		tooShortVia = tooShortVia
	)

	private fun inOut(
		name: String,
		available: Boolean
	) = CandidateTarget(name, SeparatorKind.IN_OUT, available)

	private fun signal(
		name: String,
		available: Boolean
	) = CandidateTarget(name, SeparatorKind.SEMAPHORE, available)
}
