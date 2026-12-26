/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.dispatcher.observation.BlockView
import cz.vutbr.fit.interlockSim.dispatcher.observation.DispatcherObservation
import cz.vutbr.fit.interlockSim.dispatcher.observation.QueuedTrainView
import cz.vutbr.fit.interlockSim.dispatcher.observation.ReservationView
import cz.vutbr.fit.interlockSim.dispatcher.observation.TrainPhase
import cz.vutbr.fit.interlockSim.dispatcher.observation.TrainView
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.CandidateTarget
import cz.vutbr.fit.interlockSim.sim.SeparatorKind
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * Table-driven test for [ActionValidator]: one row per [RejectionCode], exhaustiveness enforced
 * via [EnumSource] + a covered-set assertion (SP2c.3, Issue #826).
 *
 * ## Exhaustiveness contract
 *
 * [allCodesAreCovered] asserts that every value of [RejectionCode] has an entry in either
 * [SINGLE_CASES] or [BATCH_CASES]. If a new code is added to the enum without a matching
 * test-table entry, [allCodesAreCovered] fails the build immediately.
 *
 * [eachSingleActionCodeProducesRejection] and [eachBatchCodeProducesRejection] then verify
 * each covered code actually triggers the expected [ValidationVerdict.Rejected] result.
 */
@DisplayName("ActionValidator — table-driven test: one row per RejectionCode (SP2c.3 #826)")
class ActionValidatorTableTest {
	companion object {
		// ── Shared test infrastructure ─────────────────────────────────────────

		/** Endpoint names used across all scenarios. None overlaps with [BLOCK_IDS]. */
		val VALID_ENDPOINTS: Set<String> = setOf("A", "B", "C", "D", "sigA", "sigB")

		/** Block IDs that must never be used as endpoint names. */
		val BLOCK_IDS: Set<String> = setOf("kA", "kB", "kC")

		/** Default station capacity used in scenarios. */
		const val CAPACITY = 2

		/**
		 * The InOut subset of [VALID_ENDPOINTS]; `sigA`/`sigB` are Signals. Supplying it enables the
		 * [RejectionCode.ROUTE_SPANS_ENTRY_TO_EXIT] check (Issue #936), which is otherwise inert.
		 */
		val IN_OUT_NAMES: Set<String> = setOf("A", "B", "C", "D")

		/** Standard validator used for single-action scenarios. maxActionsPerTick = 3 (default). */
		val VALIDATOR =
			ActionValidator(
				validEndpointNames = VALID_ENDPOINTS,
				blockIds = BLOCK_IDS,
				inOutNames = IN_OUT_NAMES,
				routeTable = RouteTable.EMPTY
			)

		// ── Observation builder helpers ────────────────────────────────────────

		fun obs(
			trains: List<TrainView> = emptyList(),
			blocks: List<BlockView> = emptyList(),
			reservations: List<ReservationView> = emptyList(),
			queued: List<QueuedTrainView> = emptyList(),
			activeCount: Int = 0,
			capacity: Int = CAPACITY
		): DispatcherObservation =
			DispatcherObservation(
				tick = 1L,
				simTime = 10.0,
				trains = trains,
				blocks = blocks,
				switches = emptyList(),
				signals = emptyList(),
				reservations = reservations,
				queued = queued,
				activeCount = activeCount,
				capacity = capacity,
				appliedOutcomes = emptyList()
			)

		fun trainView(
			trainId: String,
			phase: TrainPhase = TrainPhase.RUNNING,
			frontSectionName: String? = null,
			destinationInOutName: String = "B",
			signalAheadName: String? = null
		): TrainView =
			TrainView(
				trainId = trainId,
				phase = phase,
				frontSectionName = frontSectionName,
				velocityMps = 0.0,
				accelerationMps2 = 0.0,
				destinationInOutName = destinationInOutName,
				signalAheadName = signalAheadName,
				signalAheadAspect = null,
				distanceToSignalAheadMetres = 0.0,
				waitingSinceSimTime = null,
				waitSeconds = 0.0
			)

		fun queuedView(
			trainId: String,
			destination: String = "B",
			entry: String = "A"
		): QueuedTrainView =
			QueuedTrainView(
				trainId = trainId,
				destinationInOutName = destination,
				queuedSinceSimTime = 5.0,
				entryInOutName = entry
			)

		fun reservationView(
			trainId: String,
			target: String,
			blocks: List<String> = listOf("kA", "kB")
		): ReservationView =
			ReservationView(trainId = trainId, fromEndpointName = "A", targetName = target, blockIds = blocks)

		fun blockView(
			blockId: String,
			state: TrackFacility.State,
			occupant: String? = null
		): BlockView = BlockView(blockId = blockId, state = state, occupantTrainId = occupant)

		// ── Single-action test cases ───────────────────────────────────────────
		//
		// Map: RejectionCode → (action, observation) that triggers it via validate().

		val SINGLE_CASES: Map<RejectionCode, Pair<DispatchAction, DispatcherObservation>> =
			mapOf(
				// ── Shape / identity ───────────────────────────────────────────────
				RejectionCode.BLANK_ARGUMENT to (
					DispatchAction.ApproveTrain("") to obs()
				),
				RejectionCode.UNKNOWN_TRAIN to (
					DispatchAction.ApproveTrain("Ghost") to obs()
				),
				RejectionCode.UNKNOWN_ENDPOINT to (
					DispatchAction.RequestRoute("T1", "A", "NOWHERE") to
						obs(
							trains = listOf(trainView("T1", TrainPhase.RUNNING, destinationInOutName = "NOWHERE"))
						)
				),
				RejectionCode.ENDPOINT_IS_BLOCK_ID to (
					DispatchAction.RequestRoute("T1", "kA", "B") to
						obs(
							trains = listOf(trainView("T1", TrainPhase.RUNNING, destinationInOutName = "B"))
						)
				),
				// ── approve_train ──────────────────────────────────────────────────
				RejectionCode.TRAIN_ALREADY_ACTIVE to (
					DispatchAction.ApproveTrain("T1") to
						obs(
							trains = listOf(trainView("T1", TrainPhase.RUNNING)),
							activeCount = 1
						)
				),
				// T1 is in trains with QUEUED phase but NOT in queued list — defensive/inconsistent state
				RejectionCode.TRAIN_NOT_QUEUED to (
					DispatchAction.ApproveTrain("T1") to
						obs(
							trains = listOf(trainView("T1", TrainPhase.QUEUED)),
							queued = emptyList() // deliberately absent
						)
				),
				RejectionCode.CAPACITY_FULL to (
					DispatchAction.ApproveTrain("T1") to
						obs(
							queued = listOf(queuedView("T1")),
							activeCount = CAPACITY, // at capacity
							capacity = CAPACITY
						)
				),
				RejectionCode.TRAIN_ALREADY_EXITED to (
					DispatchAction.ApproveTrain("T1") to
						obs(
							trains = listOf(trainView("T1", TrainPhase.EXITED))
						)
				),
				// ── request_route ──────────────────────────────────────────────────
				// #814 Symptom 3: same-target re-request
				RejectionCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET to (
					DispatchAction.RequestRoute("T1", "A", "B") to
						obs(
							trains = listOf(trainView("T1", TrainPhase.RUNNING, destinationInOutName = "B")),
							reservations = listOf(reservationView("T1", target = "B")),
							activeCount = 1
						)
				),
				RejectionCode.ROUTE_HELD_TO_DIFFERENT_TARGET to (
					DispatchAction.RequestRoute("T1", "A", "B") to
						obs(
							trains = listOf(trainView("T1", TrainPhase.RUNNING, destinationInOutName = "B")),
							reservations = listOf(reservationView("T1", target = "C")), // target C, not B
							activeCount = 1
						)
				),
				// T1 is only in queued (not yet admitted)
				RejectionCode.TRAIN_NOT_ADMITTED to (
					DispatchAction.RequestRoute("T1", "A", "B") to
						obs(
							queued = listOf(queuedView("T1", "B"))
						)
				),
				// T1 is active but toEndpoint != destinationInOutName
				RejectionCode.TARGET_NOT_TRAIN_DESTINATION to (
					DispatchAction.RequestRoute("T1", "A", "C") to
						obs(
							trains = listOf(trainView("T1", TrainPhase.RUNNING, destinationInOutName = "B")), // dest B, not C
							activeCount = 1
						)
				),
				// Section hop sigA -> sigB, but T1's input facing sigA lists only B one section ahead:
				// sigB is behind the train or further away (Issue #1378).
				RejectionCode.TARGET_NOT_NEXT_SECTION to (
					DispatchAction.RequestRoute("T1", "sigA", "sigB", RouteScope.Section) to
						obs(
							trains = listOf(trainView("T1", TrainPhase.RUNNING, destinationInOutName = "B")),
							activeCount = 1
						).copy(
							innerBlockInputs =
								listOf(
									BlockInputObservation(
										blockId = "kA",
										towardSemaphoreName = "sigA",
										state = TrackFacility.State.OCCUPIED,
										ownerTrainId = "T1",
										isApproachingThisInput = true,
										pathSetUpTowardThisInput = false,
										pathAlreadyExtendedBeyond = false,
										candidateTargets = listOf(CandidateTarget("B", SeparatorKind.IN_OUT, available = true))
									)
								)
						)
				),
				// Issue #1590: T1 stands its planned dwell on its station track; nothing beyond sigA before its ready second.
				RejectionCode.TRAIN_DWELLING to (
					DispatchAction.RequestRoute("T1", "sigA", "sigB", RouteScope.Section) to
						obs(
							trains = listOf(trainView("T1", TrainPhase.RUNNING, destinationInOutName = "B")),
							activeCount = 1
						).copy(
							innerBlockInputs =
								listOf(
									BlockInputObservation(
										blockId = "kA",
										towardSemaphoreName = "sigA",
										state = TrackFacility.State.OCCUPIED,
										ownerTrainId = "T1",
										isApproachingThisInput = true,
										pathSetUpTowardThisInput = false,
										pathAlreadyExtendedBeyond = false,
										candidateTargets = listOf(CandidateTarget("sigB", SeparatorKind.SEMAPHORE, available = true)),
										ownerAwaitsPlannedDeparture = true,
										ownerReadySecond = 120.0
									)
								)
						)
				),
				// T1 is HELD at sigA, but fromEndpointName = sigB (wrong origin)
				RejectionCode.ORIGIN_NOT_AT_TRAIN_POSITION to (
					DispatchAction.RequestRoute("T1", "sigB", "B") to
						obs(
							trains =
								listOf(
									trainView(
										"T1",
										TrainPhase.HELD,
										destinationInOutName = "B", // matches toEndpointName → TARGET check passes
										signalAheadName = "sigA" // HELD at sigA, not sigB
									)
								),
							activeCount = 1
						)
				),
				// Both endpoints are InOuts: the route would span the station entry-to-exit (#936).
				// T1 is RUNNING and bound for B, so every earlier request_route check passes and this
				// row isolates the span rule — the codes above deliberately keep priority over it.
				RejectionCode.ROUTE_SPANS_ENTRY_TO_EXIT to (
					DispatchAction.RequestRoute("T1", "A", "B") to
						obs(
							trains = listOf(trainView("T1", TrainPhase.RUNNING, destinationInOutName = "B")),
							activeCount = 1
						)
				),
				// All blocks owned by other trains — no plausible free path
				RejectionCode.NO_FREE_PATH to (
					DispatchAction.RequestRoute("T1", "A", "B") to
						obs(
							trains = listOf(trainView("T1", TrainPhase.RUNNING, destinationInOutName = "B")),
							blocks =
								listOf(
									blockView("kA", TrackFacility.State.RESERVED, "T2"),
									blockView("kB", TrackFacility.State.OCCUPIED, "T2"),
									blockView("kC", TrackFacility.State.RESERVED, "T2")
								),
							activeCount = 2
						)
				),
				// ── cancel_route ───────────────────────────────────────────────────
				RejectionCode.NO_ROUTE_HELD to (
					DispatchAction.CancelRoute("T1") to
						obs(
							trains = listOf(trainView("T1", TrainPhase.RUNNING)),
							reservations = emptyList(), // no reservation
							activeCount = 1
						)
				),
				// T1 is on block kA (OCCUPIED) which is in its reservation
				RejectionCode.TRAIN_ON_RESERVED_BLOCK to (
					DispatchAction.CancelRoute("T1") to
						obs(
							trains =
								listOf(
									trainView("T1", TrainPhase.RUNNING, frontSectionName = "kA")
								),
							blocks =
								listOf(
									blockView("kA", TrackFacility.State.OCCUPIED, "T1")
								),
							reservations = listOf(reservationView("T1", target = "B", blocks = listOf("kA", "kB"))),
							activeCount = 1
						)
				)
			)

		// ── Batch-level test cases ─────────────────────────────────────────────
		//
		// Map: RejectionCode → (list of actions, observation) that triggers the code
		// via validateBatch(). The first occurrence of the code in the batch result is asserted.

		val BATCH_CASES: Map<RejectionCode, Pair<List<DispatchAction>, DispatcherObservation>> =
			mapOf(
				// Second occurrence of identical action → DUPLICATE
				RejectionCode.DUPLICATE_ACTION_THIS_TICK to (
					listOf(
						DispatchAction.ApproveTrain("Ghost"), // first: UNKNOWN_TRAIN
						DispatchAction.ApproveTrain("Ghost") // second: DUPLICATE
					) to obs()
				),
				// maxActionsPerTick = 1, two valid actions → second gets ACTION_LIMIT_EXCEEDED
				RejectionCode.ACTION_LIMIT_EXCEEDED to (
					listOf(
						DispatchAction.ApproveTrain("T1"),
						DispatchAction.ApproveTrain("T2")
					) to
						obs(
							queued = listOf(queuedView("T1"), queuedView("T2")),
							activeCount = 0,
							capacity = CAPACITY
						)
				)
			)

		/** All [RejectionCode] values that have at least one test scenario. */
		val ALL_COVERED_CODES: Set<RejectionCode> = SINGLE_CASES.keys + BATCH_CASES.keys
	}

	// ── Exhaustiveness assertion ───────────────────────────────────────────────

	@Test
	@DisplayName("every RejectionCode has a test scenario in either SINGLE_CASES or BATCH_CASES")
	fun allCodesAreCovered() {
		val uncovered = RejectionCode.entries.toSet() - ALL_COVERED_CODES
		assert(uncovered.isEmpty()) {
			"Missing test-table entries for RejectionCode values: $uncovered. " +
				"Add one row per code to SINGLE_CASES or BATCH_CASES."
		}
	}

	// ── Single-action parameterized test ──────────────────────────────────────

	@ParameterizedTest(name = "[{index}] {0} — produces Rejected with that code")
	@EnumSource(RejectionCode::class)
	@DisplayName("each single-action RejectionCode produces Rejected with the expected code")
	fun eachSingleActionCodeProducesRejection(code: RejectionCode) {
		val entry = SINGLE_CASES[code] ?: return // batch-only codes tested separately
		val (action, observation) = entry

		val verdict = VALIDATOR.validate(action, observation)

		assertThat(verdict, name = "verdict for $code")
			.isInstanceOf(ValidationVerdict.Rejected::class)
		assertThat((verdict as ValidationVerdict.Rejected).code, name = "code for $code")
			.isEqualTo(code)
		// ValidationVerdict.Rejected contract: detail is never empty (ValidationVerdict KDoc).
		assertThat(verdict.detail, name = "detail non-empty for $code")
			.isNotEmpty()
	}

	// ── Batch-level parameterized test ────────────────────────────────────────

	@ParameterizedTest(name = "[{index}] {0} — produced somewhere in validateBatch result")
	@EnumSource(RejectionCode::class)
	@DisplayName("each batch-level RejectionCode appears in validateBatch result")
	fun eachBatchCodeProducesRejection(code: RejectionCode) {
		val entry = BATCH_CASES[code] ?: return // single-action codes tested separately
		val (actions, observation) = entry

		// ACTION_LIMIT_EXCEEDED needs a tighter limit — use maxActionsPerTick = 1 for that case
		val validator =
			if (code == RejectionCode.ACTION_LIMIT_EXCEEDED) {
				ActionValidator(
					validEndpointNames = VALID_ENDPOINTS,
					blockIds = BLOCK_IDS,
					maxActionsPerTick = 1,
					routeTable = RouteTable.EMPTY
				)
			} else {
				VALIDATOR
			}

		val results = validator.validateBatch(actions, observation)
		val rejectedCodes = results.mapNotNull { (_, v) -> (v as? ValidationVerdict.Rejected)?.code }

		assertThat(rejectedCodes, name = "rejected codes in batch for $code").contains(code)
		// ValidationVerdict.Rejected contract: detail is never empty (ValidationVerdict KDoc).
		val firstMatching = results.mapNotNull { (_, v) -> v as? ValidationVerdict.Rejected }.first { it.code == code }
		assertThat(firstMatching.detail, name = "detail non-empty for $code").isNotEmpty()
	}

	// ── Batch-ordering guard tests (protect the subtle validateBatch ordering) ──────────────

	@Test
	@DisplayName("default maxActionsPerTick=3: the 4th valid action is ACTION_LIMIT_EXCEEDED (boundary)")
	fun defaultLimitBoundaryIsThree() {
		// VALIDATOR uses the default maxActionsPerTick = 3. Four distinct valid ApproveTrain
		// actions against a station with room for all: the first three are Valid, the fourth is
		// ACTION_LIMIT_EXCEEDED. Guards the default-boundary off-by-one (2-allowed-3rd-rejected
		// or 3-allowed-4th-also-allowed would both fail this).
		val observation =
			obs(
				queued = listOf(queuedView("T1"), queuedView("T2"), queuedView("T3"), queuedView("T4")),
				activeCount = 0,
				capacity = 4
			)
		val actions =
			listOf(
				DispatchAction.ApproveTrain("T1"),
				DispatchAction.ApproveTrain("T2"),
				DispatchAction.ApproveTrain("T3"),
				DispatchAction.ApproveTrain("T4")
			)
		val results = VALIDATOR.validateBatch(actions, observation)
		assertThat(results[0].second, name = "1st action").isEqualTo(ValidationVerdict.Valid)
		assertThat(results[1].second, name = "2nd action").isEqualTo(ValidationVerdict.Valid)
		assertThat(results[2].second, name = "3rd action").isEqualTo(ValidationVerdict.Valid)
		assertThat(results[3].second, name = "4th action").isInstanceOf(ValidationVerdict.Rejected::class)
		assertThat((results[3].second as ValidationVerdict.Rejected).code, name = "4th action code")
			.isEqualTo(RejectionCode.ACTION_LIMIT_EXCEEDED)
	}

	@Test
	@DisplayName("duplicate tracking short-circuits before the limit check: 4x same action")
	fun duplicateShortCircuitsBeforeLimit() {
		// The same valid action four times: the first is Valid (and consumes one slot), the next
		// three are DUPLICATE_ACTION_THIS_TICK and never reach the limit check. If someone
		// reorders `seenActions.add` after the limit check, this would flip to ACTION_LIMIT_EXCEEDED.
		val observation = obs(queued = listOf(queuedView("T1")), activeCount = 0, capacity = 4)
		val action = DispatchAction.ApproveTrain("T1")
		val results = VALIDATOR.validateBatch(listOf(action, action, action, action), observation)
		assertThat(results[0].second, name = "1st").isEqualTo(ValidationVerdict.Valid)
		assertThat((results[1].second as ValidationVerdict.Rejected).code, name = "2nd code")
			.isEqualTo(RejectionCode.DUPLICATE_ACTION_THIS_TICK)
		assertThat((results[2].second as ValidationVerdict.Rejected).code, name = "3rd code")
			.isEqualTo(RejectionCode.DUPLICATE_ACTION_THIS_TICK)
		assertThat((results[3].second as ValidationVerdict.Rejected).code, name = "4th code")
			.isEqualTo(RejectionCode.DUPLICATE_ACTION_THIS_TICK)
	}

	// ── destination guard (Issue #1461) ──────────────────────────────────────

	@Test
	@DisplayName(
		"a listed Signal while the own exit is free one section ahead is TARGET_NOT_TOWARD_OWN_EXIT, no legacy code"
	)
	fun signalWhileOwnExitIsFreeIsNotTowardOwnExit() {
		val observation =
			obs(trains = listOf(trainView("T1", TrainPhase.RUNNING, destinationInOutName = "B")), activeCount = 1).copy(
				innerBlockInputs =
					listOf(
						BlockInputObservation(
							blockId = "kA",
							towardSemaphoreName = "sigA",
							state = TrackFacility.State.OCCUPIED,
							ownerTrainId = "T1",
							isApproachingThisInput = true,
							pathSetUpTowardThisInput = false,
							pathAlreadyExtendedBeyond = false,
							candidateTargets =
								listOf(
									CandidateTarget("B", SeparatorKind.IN_OUT, available = true),
									CandidateTarget("sigB", SeparatorKind.SEMAPHORE, available = true)
								),
							destinationName = "B"
						)
					)
			)

		val verdict = VALIDATOR.validate(DispatchAction.RequestRoute("T1", "sigA", "sigB", RouteScope.Section), observation)

		assertThat(verdict).isInstanceOf(ValidationVerdict.Rejected::class)
		val rejected = verdict as ValidationVerdict.Rejected
		assertThat(rejected.denial.code).isEqualTo(DenialCode.TARGET_NOT_TOWARD_OWN_EXIT)
		assertThat(rejected.denial.alternatives).isEqualTo(listOf("B"))
		assertThat(rejected.code, name = "legacy code").isNull()
		assertThat(rejected.detail).contains("Its NEXT SECTION is from 'sigA' to 'B'.")
	}

	// ── queued train: the entry InOut (Issue #1415) ─────────────────────────────────

	/**
	 * A route table whose InOut `A` starts one pair, to `sigA`; `C` starts one pair, to `sigB`. A MockK
	 * stub: the RouteTable constructor is internal to :core, and this test isolates the validator's
	 * decisions from the table; firstOfferedEntryRoute itself is tested in :core on real networks.
	 */
	private val entryRouteTable: RouteTable =
		mockk {
			every { firstOfferedEntryRoute(any()) } returns null
			every { firstOfferedEntryRoute("A") } returns tableEntry("A", "sigA")
			every { firstOfferedEntryRoute("C") } returns tableEntry("C", "sigB")
		}

	private fun tableEntry(
		from: String,
		to: String
	): RouteTableEntry =
		RouteTableEntry(from, to, "$from-$to", listOf("k-$from"), emptyList(), emptyList(), emptyList(), null)

	private val entryValidator =
		ActionValidator(
			validEndpointNames = VALID_ENDPOINTS,
			blockIds = BLOCK_IDS,
			inOutNames = IN_OUT_NAMES,
			routeTable = entryRouteTable
		)

	/** The projector's shape: a queued train is in the queue and, with phase QUEUED, in the train list. */
	private fun queuedObs(entry: String): DispatcherObservation =
		obs(
			trains = listOf(trainView("T1", TrainPhase.QUEUED, destinationInOutName = "B")),
			queued = listOf(queuedView("T1", "B", entry = entry))
		)

	@Test
	@DisplayName("#1415: a queued train at a four-InOut station can be given its first offered entry route")
	fun queuedTrainMayGetItsFirstOfferedEntryRoute() {
		val verdict =
			entryValidator.validate(
				DispatchAction.RequestRoute("T1", "A", "sigA", RouteScope.Section),
				queuedObs("A")
			)

		assertThat(verdict).isEqualTo(ValidationVerdict.Valid)
	}

	@Test
	@DisplayName("#1415: the entry route stays Valid with real-shaped block inputs (not built by the projector)")
	fun queuedTrainEntryRouteIsValidWithRealBlockInputs() {
		val input =
			BlockInputObservation(
				blockId = "kA",
				towardSemaphoreName = "A",
				state = TrackFacility.State.FREE,
				ownerTrainId = "T1",
				isApproachingThisInput = false,
				pathSetUpTowardThisInput = false,
				pathAlreadyExtendedBeyond = false,
				candidateTargets = listOf(CandidateTarget("sigA", SeparatorKind.SEMAPHORE, available = true)),
				destinationName = "B"
			)
		val observation =
			queuedObs("A").copy(
				blocks = listOf(blockView("kA", TrackFacility.State.FREE)),
				innerBlockInputs = listOf(input)
			)

		val verdict =
			entryValidator.validate(DispatchAction.RequestRoute("T1", "A", "sigA", RouteScope.Section), observation)

		assertThat(verdict).isEqualTo(ValidationVerdict.Valid)
		val wrongTarget =
			entryValidator.validate(DispatchAction.RequestRoute("T1", "A", "sigB", RouteScope.Section), observation)
		assertThat((wrongTarget as ValidationVerdict.Rejected).code).isEqualTo(RejectionCode.TRAIN_NOT_ADMITTED)
	}

	@Test
	@DisplayName("#1415: a queued train only in the queue list gets its entry route too")
	fun queuedOnlyTrainMayGetItsFirstOfferedEntryRoute() {
		val verdict =
			entryValidator.validate(
				DispatchAction.RequestRoute("T1", "A", "sigA", RouteScope.Section),
				obs(queued = listOf(queuedView("T1", "B", entry = "A")))
			)

		assertThat(verdict).isEqualTo(ValidationVerdict.Valid)
	}

	@Test
	@DisplayName("#1415: a queued train's route from another InOut is refused and names the entry route")
	fun queuedTrainFromAnotherInOutIsRefusedWithItsEntry() {
		val verdict =
			entryValidator.validate(
				DispatchAction.RequestRoute("T1", "A", "sigA", RouteScope.Section),
				queuedObs("C")
			)

		assertThat(verdict).isInstanceOf(ValidationVerdict.Rejected::class)
		val rejected = verdict as ValidationVerdict.Rejected
		assertThat(rejected.code).isEqualTo(RejectionCode.ORIGIN_NOT_AT_TRAIN_POSITION)
		assertThat(rejected.denial.alternatives).isEqualTo(listOf("C"))
		assertThat(rejected.detail).contains("fromEndpointName must be 'C'")
		assertThat(rejected.detail).contains("toEndpointName 'sigB'")
	}

	@Test
	@DisplayName("#1415: a queued train's route from a Signal is refused with its entry")
	fun queuedTrainFromASignalIsRefused() {
		val verdict =
			entryValidator.validate(
				DispatchAction.RequestRoute("T1", "sigA", "sigB", RouteScope.Section),
				queuedObs("A")
			)

		assertThat(verdict).isInstanceOf(ValidationVerdict.Rejected::class)
		val rejected = verdict as ValidationVerdict.Rejected
		assertThat(rejected.code).isEqualTo(RejectionCode.ORIGIN_NOT_AT_TRAIN_POSITION)
		assertThat(rejected.denial.alternatives).isEqualTo(listOf("A"))
	}

	@Test
	@DisplayName("#1415: from the entry to another target than the first offered route stays not admitted")
	fun queuedTrainToAnotherTargetIsNotAdmitted() {
		val verdict =
			entryValidator.validate(
				DispatchAction.RequestRoute("T1", "A", "sigB", RouteScope.Section),
				queuedObs("A")
			)

		assertThat((verdict as ValidationVerdict.Rejected).code).isEqualTo(RejectionCode.TRAIN_NOT_ADMITTED)
	}

	@Test
	@DisplayName("#1415: without a tabled entry route the queued train stays not admitted (fail closed)")
	fun queuedTrainWithoutRouteTableIsNotAdmitted() {
		val verdict = VALIDATOR.validate(DispatchAction.RequestRoute("T1", "A", "sigA", RouteScope.Section), queuedObs("A"))

		assertThat((verdict as ValidationVerdict.Rejected).code).isEqualTo(RejectionCode.TRAIN_NOT_ADMITTED)
	}

	@Test
	@DisplayName("#1415: a queued train with a blank entry gets no route (fail closed)")
	fun queuedTrainWithBlankEntryIsRefused() {
		val verdict =
			entryValidator.validate(
				DispatchAction.RequestRoute("T1", "A", "sigA", RouteScope.Section),
				queuedObs(" ")
			)

		assertThat(verdict).isInstanceOf(ValidationVerdict.Rejected::class)
		assertThat((verdict as ValidationVerdict.Rejected).code).isEqualTo(RejectionCode.ORIGIN_NOT_AT_TRAIN_POSITION)
		assertThat(verdict.denial.alternatives).isEqualTo(emptyList<String>())
	}
}
