/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.testutil.emptySnapshot
import cz.vutbr.fit.interlockSim.testutil.inOutCandidate
import cz.vutbr.fit.interlockSim.testutil.semaphoreCandidate
import cz.vutbr.fit.interlockSim.testutil.semaphoreCandidates
import kotlin.test.Test

/**
 * Direct unit tests for [RuleBasedDispatcher] — the branch-level coverage that the
 * `RuleBasedDispatcherDeterminismTest` integration gate cannot provide on its own
 * (determinism verifies cross-run consistency, not branch correctness).
 *
 * [decide] is now a pure function over [DispatchObservation]/[BlockInputObservation]
 * value classes (Issue #729 / SP0.7), so these tests build observations directly —
 * no mocks or fake contexts required.
 *
 * @since Issue #540 (SP0.1 — Goal 10); rewritten for the pure seam in Issue #729
 *   (SP0.7 — Goal 10)
 */
class RuleBasedDispatcherTest {
	// ── Test data builders ──────────────────────────────────────────────────

	private fun observation(
		approvedTrainCount: Int = 0,
		unapprovedTrains: List<QueuedTrainObservation> = emptyList(),
		innerBlockInputs: List<BlockInputObservation> = emptyList(),
		outerBlockInputs: List<BlockInputObservation> = emptyList()
	): DispatchObservation =
		DispatchObservation(
			snapshot = emptySnapshot().copy(trainPositions = List(approvedTrainCount) { fakeTrainPosition() }),
			unapprovedTrains = unapprovedTrains,
			innerBlockInputs = innerBlockInputs,
			outerBlockInputs = outerBlockInputs
		)

	private fun fakeTrainPosition() =
		cz.vutbr.fit.interlockSim.ports.TrainPositionReading(
			trainId = "placeholder",
			velocity = 0.0,
			acceleration = 0.0,
			totalDistance = 0.0,
			frontSectionName = null
		)

	private fun queued(
		trainId: String,
		destinationInOutName: String = "outA"
	): QueuedTrainObservation = QueuedTrainObservation(trainId, destinationInOutName, entryInOutName = "inA")

	/**
	 * Builds an input. [candidateTargets] defaults to the one available semaphore named by
	 * [targetName] (none when it is `null`), so the cases that only name a target read
	 * compactly; a case about the choice itself passes an explicit list.
	 */
	private fun input(
		state: TrackFacility.State,
		towardSemaphoreName: String = "sem",
		targetName: String? = "nextSep",
		candidateTargets: List<CandidateTarget>? = null,
		ownerTrainId: String? = null,
		isApproachingThisInput: Boolean = false,
		pathSetUpTowardThisInput: Boolean = false,
		pathAlreadyExtendedBeyond: Boolean = false,
		awaitingRouteExtension: Boolean = false,
		heldRouteEndName: String? = null,
		blockId: String = "block"
	): BlockInputObservation =
		BlockInputObservation(
			blockId = blockId,
			towardSemaphoreName = towardSemaphoreName,
			candidateTargets = candidateTargets ?: semaphoreCandidates(targetName),
			state = state,
			ownerTrainId = ownerTrainId,
			isApproachingThisInput = isApproachingThisInput,
			pathSetUpTowardThisInput = pathSetUpTowardThisInput,
			pathAlreadyExtendedBeyond = pathAlreadyExtendedBeyond,
			awaitingRouteExtension = awaitingRouteExtension,
			heldRouteEndName = heldRouteEndName
		)

	// ── Admission ────────────────────────────────────────────────────────────

	/** decide() admits queued trains in FIFO order up to maxConcurrentTrains */
	@Test
	fun admitsUpToCap() {
		val trains = (1..5).map { queued("T$it") }
		val dispatcher = RuleBasedDispatcher(maxConcurrentTrains = 2)

		val decisions = dispatcher.decide(observation(unapprovedTrains = trains))

		assertThat(decisions).containsExactly(
			HighLevelCommand.ApproveTrain("T1"),
			HighLevelCommand.ApproveTrain("T2")
		)
	}

	/** decide() respects a higher maxConcurrentTrains */
	@Test
	fun respectsHigherCap() {
		val trains = (1..5).map { queued("T$it") }
		val dispatcher = RuleBasedDispatcher(maxConcurrentTrains = 3)

		val decisions = dispatcher.decide(observation(unapprovedTrains = trains))

		assertThat(decisions).containsExactly(
			HighLevelCommand.ApproveTrain("T1"),
			HighLevelCommand.ApproveTrain("T2"),
			HighLevelCommand.ApproveTrain("T3")
		)
	}

	/** decide() partially admits when already-approved trains occupy some slots */
	@Test
	fun admitsRemainingSlotsOnly() {
		val trains = (1..3).map { queued("T$it") }
		val dispatcher = RuleBasedDispatcher(maxConcurrentTrains = 2)

		val decisions = dispatcher.decide(observation(approvedTrainCount = 1, unapprovedTrains = trains))

		assertThat(decisions).containsExactly(HighLevelCommand.ApproveTrain("T1"))
	}

	/** decide() admits all trains when queue size is below the cap */
	@Test
	fun admitsAllWhenBelowCap() {
		val dispatcher = RuleBasedDispatcher(maxConcurrentTrains = 2)

		val decisions = dispatcher.decide(observation(unapprovedTrains = listOf(queued("only"))))

		assertThat(decisions).containsExactly(HighLevelCommand.ApproveTrain("only"))
	}

	/** decide() with an empty queue and no block inputs returns NoAction */
	@Test
	fun emptyQueueAndFreeReturnsNoAction() {
		val dispatcher = RuleBasedDispatcher()

		val decisions = dispatcher.decide(observation())

		assertThat(decisions).containsExactly(HighLevelCommand.NoOp())
	}

	// ── Path advancement — OCCUPIED branch ──────────────────────────────────

	/** FREE block input: no reservation, NoAction */
	@Test
	fun freeInputMakesNoReservation() {
		val dispatcher = RuleBasedDispatcher()

		val decisions = dispatcher.decide(observation(outerBlockInputs = listOf(input(TrackFacility.State.FREE))))

		assertThat(decisions).containsExactly(HighLevelCommand.NoOp())
	}

	/** OCCUPIED input, train not approaching: no reservation */
	@Test
	fun occupiedNotApproachingMakesNoReservation() {
		val dispatcher = RuleBasedDispatcher()
		val observed =
			observation(
				outerBlockInputs =
					listOf(input(TrackFacility.State.OCCUPIED, ownerTrainId = "T1", isApproachingThisInput = false))
			)

		val decisions = dispatcher.decide(observed)

		assertThat(decisions).containsExactly(HighLevelCommand.NoOp())
	}

	/** OCCUPIED input, approaching, already extended: idempotent skip */
	@Test
	fun occupiedApproachingAlreadyExtendedSkips() {
		val dispatcher = RuleBasedDispatcher()
		val observed =
			observation(
				outerBlockInputs =
					listOf(
						input(
							TrackFacility.State.OCCUPIED,
							ownerTrainId = "T1",
							isApproachingThisInput = true,
							pathAlreadyExtendedBeyond = true
						)
					)
			)

		val decisions = dispatcher.decide(observed)

		assertThat(decisions).containsExactly(HighLevelCommand.NoOp())
	}

	/** OCCUPIED input, approaching, extended but awaiting an extension: reserves (Issue #1060) */
	@Test
	fun occupiedApproachingExtendedButAwaitingExtensionReserves() {
		val dispatcher = RuleBasedDispatcher()
		val observed =
			observation(
				outerBlockInputs =
					listOf(
						input(
							TrackFacility.State.OCCUPIED,
							towardSemaphoreName = "zB",
							targetName = "doA1",
							ownerTrainId = "T1",
							isApproachingThisInput = true,
							pathAlreadyExtendedBeyond = true,
							awaitingRouteExtension = true
						)
					)
			)

		val decisions = dispatcher.decide(observed)

		assertThat(decisions).containsExactly(HighLevelCommand.ReservePath("T1", "zB", "doA1"))
	}

	// ── Same-target re-request guard (Issue #1244) ──────────────────────────

	/** An input of [trainId] standing at `zB` awaiting an extension, choosing between `doA1` and `doA2`. */
	private fun awaitingInput(
		trainId: String,
		heldRouteEndName: String?,
		blockId: String = "kB"
	): BlockInputObservation =
		input(
			TrackFacility.State.OCCUPIED,
			towardSemaphoreName = "zB",
			candidateTargets = listOf(semaphoreCandidate("doA1", true), semaphoreCandidate("doA2", true)),
			ownerTrainId = trainId,
			isApproachingThisInput = true,
			pathAlreadyExtendedBeyond = true,
			awaitingRouteExtension = true,
			heldRouteEndName = heldRouteEndName,
			blockId = blockId
		)

	/** [awaitingInput] of `T1` holding a route that ends at `doA1`, then a `T2` input at `za` picking [t2Target]. */
	private fun awaitingT1HoldingDoA1ThenT2Picking(t2Target: String): DispatchObservation =
		observation(
			innerBlockInputs =
				listOf(
					awaitingInput("T1", heldRouteEndName = "doA1"),
					input(
						TrackFacility.State.OCCUPIED,
						towardSemaphoreName = "za",
						targetName = t2Target,
						ownerTrainId = "T2",
						isApproachingThisInput = true,
						blockId = "kA"
					)
				)
		)

	/** awaiting input picking its held route end: no ReservePath; another input still reserves (#1244) */
	@Test
	fun awaitingInputDoesNotReRequestTheRouteItHolds() {
		val decisions = RuleBasedDispatcher().decide(awaitingT1HoldingDoA1ThenT2Picking("zb"))

		assertThat(decisions).containsExactly(HighLevelCommand.ReservePath("T2", "za", "zb"))
	}

	/**
	 * Pins the guard's place before the same-tick claim: the skipped awaiting input must not claim
	 * its held end, or a later input picking that separator would be deferred for nothing.
	 */
	@Test
	fun skippedAwaitingInputDoesNotClaimItsHeldEnd() {
		val decisions = RuleBasedDispatcher().decide(awaitingT1HoldingDoA1ThenT2Picking("doA1"))

		assertThat(decisions).containsExactly(HighLevelCommand.ReservePath("T2", "za", "doA1"))
	}

	/** awaiting input whose held route ends elsewhere: reserves the pick as before (#1244) */
	@Test
	fun awaitingInputWithADifferentHeldEndReserves() {
		val dispatcher = RuleBasedDispatcher()
		val observed = observation(innerBlockInputs = listOf(awaitingInput("T1", heldRouteEndName = "doA2")))

		val decisions = dispatcher.decide(observed)

		assertThat(decisions).containsExactly(HighLevelCommand.ReservePath("T1", "zB", "doA1"))
	}

	/** a held route end on a non-awaiting OCCUPIED or RESERVED input is ignored (#1244) */
	@Test
	fun heldRouteEndOnANonAwaitingInputIsIgnored() {
		val dispatcher = RuleBasedDispatcher()
		val observed =
			observation(
				innerBlockInputs =
					listOf(
						input(
							TrackFacility.State.OCCUPIED,
							towardSemaphoreName = "za",
							targetName = "zb",
							ownerTrainId = "T1",
							isApproachingThisInput = true,
							heldRouteEndName = "zb",
							blockId = "kA"
						),
						input(
							TrackFacility.State.RESERVED,
							towardSemaphoreName = "zc",
							targetName = "zd",
							ownerTrainId = "T2",
							pathSetUpTowardThisInput = true,
							heldRouteEndName = "zd",
							blockId = "kB"
						)
					)
			)

		val decisions = dispatcher.decide(observed)

		assertThat(decisions).containsExactly(
			HighLevelCommand.ReservePath("T1", "za", "zb"),
			HighLevelCommand.ReservePath("T2", "zc", "zd")
		)
	}

	/** OCCUPIED input, approaching, not extended: reserves from→to with occupant's train id */
	@Test
	fun occupiedApproachingReserves() {
		val dispatcher = RuleBasedDispatcher()
		val observed =
			observation(
				outerBlockInputs =
					listOf(
						input(
							TrackFacility.State.OCCUPIED,
							towardSemaphoreName = "za",
							targetName = "zb",
							ownerTrainId = "T1",
							isApproachingThisInput = true
						)
					)
			)

		val decisions = dispatcher.decide(observed)

		assertThat(decisions).containsExactly(HighLevelCommand.ReservePath("T1", "za", "zb"))
	}

	/** OCCUPIED input, approaching, but no FREE next separator: NoAction (train waits) */
	@Test
	fun occupiedApproachingNoFreeSeparatorDefers() {
		val dispatcher = RuleBasedDispatcher()
		val observed =
			observation(
				outerBlockInputs =
					listOf(
						input(
							TrackFacility.State.OCCUPIED,
							towardSemaphoreName = "za",
							targetName = null,
							ownerTrainId = "T1",
							isApproachingThisInput = true
						)
					)
			)

		val decisions = dispatcher.decide(observed)

		assertThat(decisions).containsExactly(HighLevelCommand.NoOp())
	}

	// ── Path advancement — the target choice (Issue #970) ───────────────────

	/** the second candidate wins when the first is unavailable */
	@Test
	fun secondCandidateWinsWhenFirstUnavailable() {
		val dispatcher = RuleBasedDispatcher()
		val observed =
			observation(
				outerBlockInputs =
					listOf(
						input(
							TrackFacility.State.OCCUPIED,
							towardSemaphoreName = "zA",
							candidateTargets = listOf(semaphoreCandidate("doB1", false), semaphoreCandidate("doB2", true)),
							ownerTrainId = "T1",
							isApproachingThisInput = true
						)
					)
			)

		val decisions = dispatcher.decide(observed)

		assertThat(decisions).containsExactly(HighLevelCommand.ReservePath("T1", "zA", "doB2"))
	}

	/** all candidates unavailable: NoAction */
	@Test
	fun allCandidatesUnavailableGivesNoAction() {
		val dispatcher = RuleBasedDispatcher()
		val observed =
			observation(
				outerBlockInputs =
					listOf(
						input(
							TrackFacility.State.OCCUPIED,
							towardSemaphoreName = "zA",
							candidateTargets = listOf(semaphoreCandidate("doB1", false), semaphoreCandidate("doB2", false)),
							ownerTrainId = "T1",
							isApproachingThisInput = true
						)
					)
			)

		val decisions = dispatcher.decide(observed)

		assertThat(decisions).containsExactly(HighLevelCommand.NoOp())
	}

	/** an available InOut listed second wins over an available semaphore listed first */
	@Test
	fun inOutListedSecondWins() {
		val dispatcher = RuleBasedDispatcher()
		val observed =
			observation(
				innerBlockInputs =
					listOf(
						input(
							TrackFacility.State.OCCUPIED,
							towardSemaphoreName = "doB1",
							candidateTargets = listOf(semaphoreCandidate("zB", true), inOutCandidate("B", true)),
							ownerTrainId = "T1",
							isApproachingThisInput = true
						)
					)
			)

		val decisions = dispatcher.decide(observed)

		assertThat(decisions).containsExactly(HighLevelCommand.ReservePath("T1", "doB1", "B"))
	}

	/** a train waiting for its own blocked exit gets no reservation until the bound (Issue #1299) */
	@Test
	fun waitsForOwnExitUntilTheBound() {
		val dispatcher = RuleBasedDispatcher()
		val waiting =
			input(
				TrackFacility.State.OCCUPIED,
				towardSemaphoreName = "e32",
				candidateTargets = listOf(inOutCandidate("east_exit_2", true), inOutCandidate("east_exit_1", false)),
				ownerTrainId = "T1",
				isApproachingThisInput = true
			).copy(destinationName = "east_exit_1", destinationWaitSeconds = 0.0)

		assertThat(dispatcher.decide(observation(innerBlockInputs = listOf(waiting))))
			.containsExactly(HighLevelCommand.NoOp())
		val atBound = waiting.copy(destinationWaitSeconds = ReservationTargetPolicy.OWN_EXIT_WAIT_BOUND_SECONDS)
		assertThat(dispatcher.decide(observation(innerBlockInputs = listOf(atBound))))
			.containsExactly(HighLevelCommand.ReservePath("T1", "e32", "east_exit_2"))
	}

	/** a RESERVED input set up toward this input reserves toward the chosen candidate */
	@Test
	fun reservedInputReservesTowardChosenCandidate() {
		val dispatcher = RuleBasedDispatcher()
		val observed =
			observation(
				outerBlockInputs =
					listOf(
						input(
							TrackFacility.State.RESERVED,
							towardSemaphoreName = "zA",
							candidateTargets = listOf(semaphoreCandidate("doB2", true)),
							ownerTrainId = "T2",
							pathSetUpTowardThisInput = true
						)
					)
			)

		val decisions = dispatcher.decide(observed)

		assertThat(decisions).containsExactly(HighLevelCommand.ReservePath("T2", "zA", "doB2"))
	}

	/** two inputs sharing the first available target: the second defers and does not fall through */
	@Test
	fun sharedFirstAvailableTargetSecondInputDefersWithoutFallingThrough() {
		// Pins the byte-identical claim of Issue #970: the same-tick dedup (Issue #829) still
		// works on the pick alone. A deferred input is re-evaluated next tick against a fresh
		// list; it does NOT take its second candidate in the same tick.
		val dispatcher = RuleBasedDispatcher()
		val inputK1 =
			input(
				TrackFacility.State.OCCUPIED,
				blockId = "k1",
				towardSemaphoreName = "doB1",
				candidateTargets = listOf(semaphoreCandidate("zB", true), semaphoreCandidate("zB2", true)),
				ownerTrainId = "T1",
				isApproachingThisInput = true
			)
		val inputK2 =
			input(
				TrackFacility.State.OCCUPIED,
				blockId = "k2",
				towardSemaphoreName = "doB2",
				candidateTargets = listOf(semaphoreCandidate("zB", true), semaphoreCandidate("zB3", true)),
				ownerTrainId = "T2",
				isApproachingThisInput = true
			)

		val decisions = dispatcher.decide(observation(innerBlockInputs = listOf(inputK1, inputK2)))

		assertThat(decisions).containsExactly(HighLevelCommand.ReservePath("T1", "doB1", "zB"))
	}

	// ── Path advancement — RESERVED branch ──────────────────────────────────

	/** RESERVED input, path not set up: no reservation */
	@Test
	fun reservedNotSetUpMakesNoReservation() {
		val dispatcher = RuleBasedDispatcher()
		val observed =
			observation(
				outerBlockInputs =
					listOf(input(TrackFacility.State.RESERVED, ownerTrainId = "T2", pathSetUpTowardThisInput = false))
			)

		val decisions = dispatcher.decide(observed)

		assertThat(decisions).containsExactly(HighLevelCommand.NoOp())
	}

	/** RESERVED input, set up, already extended: idempotent skip */
	@Test
	fun reservedSetUpAlreadyExtendedSkips() {
		val dispatcher = RuleBasedDispatcher()
		val observed =
			observation(
				outerBlockInputs =
					listOf(
						input(
							TrackFacility.State.RESERVED,
							ownerTrainId = "T2",
							pathSetUpTowardThisInput = true,
							pathAlreadyExtendedBeyond = true
						)
					)
			)

		val decisions = dispatcher.decide(observed)

		assertThat(decisions).containsExactly(HighLevelCommand.NoOp())
	}

	/** RESERVED input, set up, not extended: reserves from→to with block's train name */
	@Test
	fun reservedSetUpReserves() {
		val dispatcher = RuleBasedDispatcher()
		val observed =
			observation(
				outerBlockInputs =
					listOf(
						input(
							TrackFacility.State.RESERVED,
							towardSemaphoreName = "zb",
							targetName = "outB",
							ownerTrainId = "T2",
							pathSetUpTowardThisInput = true
						)
					)
			)

		val decisions = dispatcher.decide(observed)

		assertThat(decisions).containsExactly(HighLevelCommand.ReservePath("T2", "zb", "outB"))
	}

	// ── All inputs evaluated independently ──────────────────────────────────

	/** of a block's two inputs, only the genuinely eligible one yields a decision */
	@Test
	fun onlyEligibleInputYieldsDecision() {
		// Real domain data: a block's occupant can only be approaching one input
		// (TrackOccupant.nextSemaphore() is single-valued), so at most one of the
		// two BlockInputObservations built by ShuntingLoop is ever eligible. This
		// replaces the pre-#729 short-circuit test (checkBothEndsShortCircuitsOnFirstEnd):
		// under a pure decide() there is no live actuation result to short-circuit
		// on, so checkAllInputs/checkInput evaluate every input independently — the
		// assertion here is that this still yields exactly one decision per block,
		// not two.
		val dispatcher = RuleBasedDispatcher()
		val eligibleInput =
			input(
				TrackFacility.State.OCCUPIED,
				towardSemaphoreName = "semA",
				targetName = "nextA",
				ownerTrainId = "TA",
				isApproachingThisInput = true
			)
		val ineligibleInput =
			input(
				TrackFacility.State.OCCUPIED,
				towardSemaphoreName = "semB",
				targetName = "nextB",
				ownerTrainId = "TA",
				isApproachingThisInput = false
			)

		val decisions = dispatcher.decide(observation(innerBlockInputs = listOf(eligibleInput, ineligibleInput)))

		assertThat(decisions).containsExactly(HighLevelCommand.ReservePath("TA", "semA", "nextA"))
	}

	/** eligible inputs of DIFFERENT blocks with DIFFERENT targets each yield a reservation */
	@Test
	fun multipleBlocksEachYieldReservation() {
		// Documents the frozen-observation + independent-evaluation contract: a
		// reservation decision for one block does not suppress another block's
		// decision, as long as the two blocks target different separators. The
		// shell builds one BlockInputObservation per block input, and checkAllInputs
		// evaluates them all.
		val dispatcher = RuleBasedDispatcher()
		val inputK1 =
			input(
				TrackFacility.State.OCCUPIED,
				blockId = "k1",
				towardSemaphoreName = "doB1",
				targetName = "zB1",
				ownerTrainId = "T1",
				isApproachingThisInput = true
			)
		val inputK2 =
			input(
				TrackFacility.State.OCCUPIED,
				blockId = "k2",
				towardSemaphoreName = "doB2",
				targetName = "zB2",
				ownerTrainId = "T2",
				isApproachingThisInput = true
			)

		val decisions = dispatcher.decide(observation(innerBlockInputs = listOf(inputK1, inputK2)))

		assertThat(decisions).containsExactly(
			HighLevelCommand.ReservePath("T1", "doB1", "zB1"),
			HighLevelCommand.ReservePath("T2", "doB2", "zB2")
		)
	}

	/**
	 * Two DIFFERENT trains whose next-hop targets the SAME separator: only the first yields a
	 * reservation this tick, the second defers.
	 */
	@Test
	fun sameTargetSeparatorDefersSecondTrainThisTick() {
		// Goal 10 Stage A3 determinism gate (RuleBasedDispatcherDeterminismTest) found this
		// exact shape non-deterministically firing a ConflictDetectedEvent on vyhybna.xml: two
		// trains approaching a track merge (different blocks, e.g. doB1/doB2 converging on
		// separator zB) both compute the SAME free next separator as their target in the SAME
		// decide() call, since the shell resolves the candidate list once per input from a single
		// frozen observation — neither input sees the other's not-yet-applied reservation.
		// Emitting both ReservePaths lets one land as a genuine ActionValidator/registry
		// conflict purely from this same-tick race, not from any real track contention.
		// checkAllInputs now tracks separators already claimed earlier in this batch and defers
		// (returns no decision for) any later input targeting an already-claimed separator; the
		// deferred train is simply re-evaluated next tick, once the winner's reservation has
		// updated the topology and the shell recomputes a (likely different) FREE separator.
		val dispatcher = RuleBasedDispatcher()
		val inputK1 =
			input(
				TrackFacility.State.OCCUPIED,
				blockId = "k1",
				towardSemaphoreName = "doB1",
				targetName = "zB",
				ownerTrainId = "T1",
				isApproachingThisInput = true
			)
		val inputK2 =
			input(
				TrackFacility.State.OCCUPIED,
				blockId = "k2",
				towardSemaphoreName = "doB2",
				targetName = "zB",
				ownerTrainId = "T2",
				isApproachingThisInput = true
			)

		val decisions = dispatcher.decide(observation(innerBlockInputs = listOf(inputK1, inputK2)))

		assertThat(decisions).containsExactly(HighLevelCommand.ReservePath("T1", "doB1", "zB"))
	}

	/** two eligible inputs of the SAME block both yield a decision (unreachable for real data) */
	@Test
	fun sameBlockTwoEligibleInputsBothYield() {
		// This state is unreachable for real domain data: a block's occupant
		// approaches at most one input (TrackOccupant.nextSemaphore() is
		// single-valued) and a reserved block's path is set up toward at most one
		// input, so the shell never builds two eligible inputs for one block. The
		// test documents that pure decide() does NOT deduplicate by block — if the
		// invariant ever regressed, both inputs would yield a reservation rather
		// than silently collapsing to one.
		val dispatcher = RuleBasedDispatcher()
		val inputA =
			input(
				TrackFacility.State.OCCUPIED,
				blockId = "k1",
				towardSemaphoreName = "semA",
				targetName = "nextA",
				ownerTrainId = "TA",
				isApproachingThisInput = true
			)
		val inputB =
			input(
				TrackFacility.State.OCCUPIED,
				blockId = "k1",
				towardSemaphoreName = "semB",
				targetName = "nextB",
				ownerTrainId = "TB",
				isApproachingThisInput = true
			)

		val decisions = dispatcher.decide(observation(innerBlockInputs = listOf(inputA, inputB)))

		assertThat(decisions).containsExactly(
			HighLevelCommand.ReservePath("TA", "semA", "nextA"),
			HighLevelCommand.ReservePath("TB", "semB", "nextB")
		)
	}

	// ── Observation contract ─────────────────────────────────────────────────

	/** QueuedTrainObservation.destinationInOutName is preserved into the observation */
	@Test
	fun queuedDestinationInOutNameIsPreserved() {
		val observed = observation(unapprovedTrains = listOf(queued("T1", "outB")))

		assertThat(observed.unapprovedTrains.first().destinationInOutName).isEqualTo("outB")
	}

	// ── Constructor guard ───────────────────────────────────────────────────

	/** maxConcurrentTrains <= 0 is rejected */
	@Test
	fun nonPositiveCapRejected() {
		assertFailure { RuleBasedDispatcher(maxConcurrentTrains = 0) }
			.isInstanceOf<IllegalArgumentException>()
		assertFailure { RuleBasedDispatcher(maxConcurrentTrains = -1) }
			.isInstanceOf<IllegalArgumentException>()
	}

	/** default cap is the vyhybna physical capacity (2) */
	@Test
	fun defaultCapIsTwo() {
		assertThat(RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS).isEqualTo(2)
	}
}
