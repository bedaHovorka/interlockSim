/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Issue #1461: the one next-section eligibility, ReservationTargetPolicy.eligibleTarget.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.testutil.semaphoreCandidate
import kotlin.test.Test

/**
 * The full table behind [ReservationTargetPolicy.eligibleTarget] (Issue #1461, spec SP3.1 #1456 Q6):
 * 3 block states × the 16 combinations of the four flags (`isApproachingThisInput`,
 * `pathSetUpTowardThisInput`, `pathAlreadyExtendedBeyond`, `awaitingRouteExtension`) × 3 pick
 * classes (no available candidate, the pick is the held route end, any other pick).
 *
 * Before #1461 two copies of this rule existed: the state-keyed `RuleBasedDispatcher.checkInput`
 * (the Java `ShuntingLoop.checkOneEnd` shape) and the state-free `NextHopResolver.isEligible`. Both
 * are written out below as oracles, verbatim from their last version. The table asserts:
 * - `eligibleTarget` gives the old `checkInput` answer on **every** row (the control arm cannot move);
 * - the old `isEligible` gives the same answer on every row the shell can produce (the NEXT SECTION
 *   line cannot move), and every row where the two disagree is unreachable: it breaks one of the
 *   three implications `ShuntingLoop.toBlockInputObservation` derives (`isApproachingThisInput ⇒
 *   OCCUPIED`, `pathSetUpTowardThisInput ⇒ RESERVED`, `awaitingRouteExtension ⇒
 *   isApproachingThisInput`), pinned on real runs by `BlockInputObservationImplicationsTest`.
 */
class EligibleTargetTableTest {
	private enum class PickClass { NONE, HELD_END, OTHER }

	private data class Row(
		val state: TrackFacility.State,
		val approaching: Boolean,
		val setUpToward: Boolean,
		val extended: Boolean,
		val awaiting: Boolean,
		val pickClass: PickClass
	) {
		val input: BlockInputObservation =
			BlockInputObservation(
				blockId = "k1",
				towardSemaphoreName = "S1",
				state = state,
				ownerTrainId = "Train #1",
				isApproachingThisInput = approaching,
				pathSetUpTowardThisInput = setUpToward,
				pathAlreadyExtendedBeyond = extended,
				awaitingRouteExtension = awaiting,
				candidateTargets =
					when (pickClass) {
						PickClass.NONE -> listOf(semaphoreCandidate(HELD_END, false))
						PickClass.HELD_END -> listOf(semaphoreCandidate(HELD_END, true))
						PickClass.OTHER -> listOf(semaphoreCandidate(OTHER, true))
					},
				heldRouteEndName = HELD_END
			)

		/** The three implications the shell derives; a row breaking one cannot be produced. */
		val reachable: Boolean =
			(!approaching || state == TrackFacility.State.OCCUPIED) &&
				(!setUpToward || state == TrackFacility.State.RESERVED) &&
				(!awaiting || approaching)
	}

	private companion object {
		const val HELD_END = "S2"
		const val OTHER = "S3"

		/** The busy reaching candidate of the Issue #1655 row; not the held route end of the #1244 rows (`S2`). */
		const val BUSY_REACHING = "S5"

		val ROWS: List<Row> =
			TrackFacility.State.entries.flatMap { state ->
				(0 until 16).flatMap { bits ->
					PickClass.entries.map { pickClass ->
						Row(
							state = state,
							approaching = bits and 1 != 0,
							setUpToward = bits and 2 != 0,
							extended = bits and 4 != 0,
							awaiting = bits and 8 != 0,
							pickClass = pickClass
						)
					}
				}
			}

		/** `RuleBasedDispatcher.checkInput` + `reserveOrDefer` before #1461, without the claim. */
		fun oldCheckInput(input: BlockInputObservation): String? {
			val live =
				when (input.state) {
					TrackFacility.State.FREE -> {
						false
					}

					TrackFacility.State.OCCUPIED -> {
						input.isApproachingThisInput &&
							!(input.pathAlreadyExtendedBeyond && !input.awaitingRouteExtension)
					}

					TrackFacility.State.RESERVED -> {
						input.pathSetUpTowardThisInput && !input.pathAlreadyExtendedBeyond
					}
				}
			if (!live) return null
			val target = input.chosenTargetName() ?: return null
			return if (input.awaitingRouteExtension && target == input.heldRouteEndName) null else target
		}

		/** `NextHopResolver.isEligible` before #1461, returning the hop target it then used. */
		fun oldIsEligible(input: BlockInputObservation): String? {
			val eligible =
				(!input.pathAlreadyExtendedBeyond || input.awaitingRouteExtension) &&
					(input.isApproachingThisInput || input.pathSetUpTowardThisInput) &&
					input.chosenTargetName().let { chosen ->
						chosen != null && !(input.awaitingRouteExtension && chosen == input.heldRouteEndName)
					}
			return if (eligible) input.chosenTargetName() else null
		}
	}

	@Test
	fun `the table has 3 states x 16 flag combinations x 3 pick classes`() {
		assertThat(ROWS.size).isEqualTo(144)
	}

	@Test
	fun `eligibleTarget gives the old checkInput answer on every row`() {
		val differing = ROWS.filter { ReservationTargetPolicy.eligibleTarget(it.input) != oldCheckInput(it.input) }

		assertThat(differing, name = "rows where eligibleTarget differs from the old checkInput").isEmpty()
	}

	@Test
	fun `the old isEligible agrees on every reachable row`() {
		val differing = ROWS.filter { it.reachable && oldIsEligible(it.input) != oldCheckInput(it.input) }

		assertThat(differing, name = "reachable rows where the two old copies differ").isEmpty()
	}

	@Test
	fun `every row where the two old copies disagree is unreachable`() {
		val disagreeing = ROWS.filter { oldIsEligible(it.input) != oldCheckInput(it.input) }

		disagreeing.forEach { row -> assertThat(row.reachable, name = "reachable: $row").isFalse() }
	}

	@Test
	fun `an awaiting train whose pick is its held route end is not eligible - Issue 1244`() {
		val row = Row(TrackFacility.State.OCCUPIED, true, false, true, true, PickClass.HELD_END)

		assertThat(ReservationTargetPolicy.eligibleTarget(row.input)).isEqualTo(null)
	}

	@Test
	fun `an approaching train returns the pick`() {
		val row = Row(TrackFacility.State.OCCUPIED, true, false, false, false, PickClass.OTHER)

		assertThat(ReservationTargetPolicy.eligibleTarget(row.input)).isEqualTo(OTHER)
	}

	@Test
	fun `a planned train whose tracks toward its own exit are all busy is not eligible - Issue 1655`() {
		val row = Row(TrackFacility.State.OCCUPIED, true, false, false, false, PickClass.OTHER)
		val holding =
			row.input.copy(
				candidateTargets = listOf(semaphoreCandidate(OTHER, true), semaphoreCandidate(BUSY_REACHING, false)),
				destinationName = "N-Lib-2",
				destinationReachableVia = setOf(BUSY_REACHING),
				plannedVia = setOf(BUSY_REACHING)
			)

		assertThat(ReservationTargetPolicy.eligibleTarget(holding), name = "holding out").isEqualTo(null)
		assertThat(ReservationTargetPolicy.eligibleTarget(holding.copy(plannedVia = emptySet())), name = "no plan")
			.isEqualTo(OTHER)
	}
}
