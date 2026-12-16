/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Tests for RouteRequestAdmission.legalOriginsOf (Issue #1414) and RouteRequestAdmission.admits (Issue #1461).
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TimetableReading
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading
import cz.vutbr.fit.interlockSim.ports.denial.DenialClass
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission.LegalOrigins
import cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission.OriginFacts
import cz.vutbr.fit.interlockSim.testutil.inOutCandidate
import cz.vutbr.fit.interlockSim.testutil.semaphoreCandidate
import kotlin.test.Test

/**
 * Unit tests for [RouteRequestAdmission.legalOriginsOf] — the one origin rule `RequestRouteTool`
 * and `ActionValidator` share (Issue #1414) — and for [standingAtSignalName], the "standing at
 * signal" predicate it reads.
 *
 * Pure common-platform tests (KMP `commonTest`): no mocks, no JUnit 5.
 */
class RouteRequestAdmissionTest {
	private companion object {
		const val TRAIN = "Train #1"
		val IN_OUTS: Set<String> = setOf("A", "B")
		const val TRAIN_8 = "Train #8"

		/** Praha's home signal whose candidates hold both `S3` (toward N-Lib-1) and `S6`/`S7` (toward N-Lib-2). */
		const val X = "S_60_4"
		val PRAHA_IN_OUTS: Set<String> = setOf("N-Lib-1", "N-Lib-2", "S-Vin-1", "S-Vin-2")
	}

	private fun perception(
		frontSectionName: String? = "k1",
		signalAheadName: String? = "doB1",
		velocity: Double = 0.0
	): TrainPerceptionReading =
		TrainPerceptionReading(
			trainId = TRAIN,
			signalAheadName = signalAheadName,
			signalAheadAspect = Signal.STOP,
			distanceToSignalAheadMetres = 10.0,
			currentSpeedLimitMps = 10.0,
			velocity = velocity,
			acceleration = 0.0,
			totalDistance = 0.0,
			frontSectionName = frontSectionName,
			destinationInOutName = "B",
			scheduledArrivalTime = 0.0,
			isDwelling = velocity == 0.0
		)

	private fun snapshot(
		perception: TrainPerceptionReading? = null,
		origin: String? = null
	): SimulationSnapshot =
		SimulationSnapshot(
			simTime = 1.0,
			semaphores = emptyList(),
			blocks = emptyList(),
			trainPositions = emptyList(),
			timetables = listOfNotNull(origin?.let { TimetableReading(TRAIN, it, "B", 0.0, 0.0) }),
			trainPerceptions = listOfNotNull(perception)
		)

	private fun legal(
		snapshot: SimulationSnapshot,
		queued: QueuedTrainObservation? = null,
		inOutNames: Set<String> = IN_OUTS
	): LegalOrigins? = RouteRequestAdmission.legalOriginsOf(snapshot, TRAIN, queued, inOutNames)

	/** [TRAIN] queued at [entry], bound for `B`. */
	private fun queuedAt(entry: String): QueuedTrainObservation = QueuedTrainObservation(TRAIN, "B", entry)

	// ── queued train ────────────────────────────────────────────────────────

	/** Issue #1415: the queue carries the entry InOut, so the rule names it, not every InOut. */
	@Test
	fun `a queued train may start only at its entry InOut`() {
		val rule = legal(snapshot(), queued = queuedAt("A"))

		assertThat(rule).isEqualTo(LegalOrigins.AtInOut(setOf("A")))
		assertThat(rule!!.accepts("A")).isTrue()
		assertThat(rule.accepts("doB1")).isFalse()
	}

	/** Issue #1415 on a four-InOut station: another InOut than the entry is refused too. */
	@Test
	fun `a queued train at a four-InOut station may not start at another InOut`() {
		val rule = legal(snapshot(), queued = queuedAt("S-Vin-1"), inOutNames = PRAHA_IN_OUTS)

		assertThat(rule).isEqualTo(LegalOrigins.AtInOut(setOf("S-Vin-1")))
		assertThat(rule!!.accepts("S-Vin-1")).isTrue()
		assertThat(rule.accepts("S-Vin-2")).isFalse()
		assertThat(rule.accepts("N-Lib-1")).isFalse()
	}

	/** Issue #1415: a blank entry (no production path makes one) refuses every origin, never all InOuts. */
	@Test
	fun `a queued train with a blank entry fails closed`() {
		val rule = legal(snapshot(), queued = queuedAt(" "))

		assertThat(rule).isEqualTo(LegalOrigins.AtInOut(emptySet()))
		assertThat(rule!!.accepts("A")).isFalse()
		assertThat(rule.accepts("B")).isFalse()
	}

	@Test
	fun `a queued train has no origin rule without InOut names`() {
		assertThat(legal(snapshot(), queued = queuedAt("A"), inOutNames = emptySet())).isNull()
	}

	@Test
	fun `a train neither queued nor active has no origin rule`() {
		assertThat(legal(snapshot(), queued = null)).isNull()
	}

	@Test
	fun `a queued train that is already active is judged by its perception`() {
		val rule = legal(snapshot(perception(signalAheadName = "doA1")), queued = queuedAt("A"))

		assertThat(rule).isEqualTo(LegalOrigins.AtSignal("doA1"))
	}

	@Test
	fun `the facts overload names the queued entry`() {
		val facts =
			OriginFacts(
				queuedEntryInOutName = "B",
				isActive = false,
				frontSectionName = null,
				timetableOriginName = null,
				signalAheadName = null,
				velocity = 0.0
			)

		assertThat(RouteRequestAdmission.legalOriginsOf(facts, IN_OUTS)).isEqualTo(LegalOrigins.AtInOut(setOf("B")))
	}

	// ── approved, not yet entered ───────────────────────────────────────────

	@Test
	fun `an approved train without a front section starts at its timetable origin`() {
		val rule = legal(snapshot(perception(frontSectionName = null, signalAheadName = null), origin = "A"))

		assertThat(rule).isEqualTo(LegalOrigins.AtEntry("A", null))
		assertThat(rule!!.names).isEqualTo(setOf("A"))
	}

	@Test
	fun `a not-yet-entered train whose entry route reaches a signal starts at that signal`() {
		val rule = legal(snapshot(perception(frontSectionName = null, signalAheadName = "doA1"), origin = "A"))

		// The entry route already reaches doA1 and the train stands still, so the standing rule
		// narrows the origin to the signal (RequestRouteTool applied both checks in sequence).
		assertThat(rule).isEqualTo(LegalOrigins.AtSignal("doA1", entryInOut = "A"))
		assertThat(rule!!.accepts("doA1")).isTrue()
		assertThat(rule.accepts("A")).isFalse()
	}

	@Test
	fun `a moving not-yet-entered train may start at its entry or at its signal ahead`() {
		val rule =
			legal(
				snapshot(perception(frontSectionName = null, signalAheadName = "doA1", velocity = 2.0), origin = "A")
			)

		assertThat(rule).isEqualTo(LegalOrigins.AtEntry("A", "doA1"))
		assertThat(rule!!.names).isEqualTo(setOf("A", "doA1"))
	}

	@Test
	fun `a not-yet-entered train without a timetable falls back to the standing rule`() {
		val rule = legal(snapshot(perception(frontSectionName = null, signalAheadName = "doA1"), origin = null))

		assertThat(rule).isEqualTo(LegalOrigins.AtSignal("doA1"))
	}

	@Test
	fun `a blank timetable origin counts as no timetable`() {
		val rule = legal(snapshot(perception(frontSectionName = null, signalAheadName = null), origin = " "))

		assertThat(rule).isNull()
	}

	// ── entered train ───────────────────────────────────────────────────────

	@Test
	fun `a train standing at a signal starts at that signal`() {
		val rule = legal(snapshot(perception(signalAheadName = "doB1"), origin = "A"))

		assertThat(rule).isEqualTo(LegalOrigins.AtSignal("doB1"))
	}

	@Test
	fun `a running train has no origin rule`() {
		// Neither layer constrains a moving train's origin: its signal ahead changes under the
		// dispatcher's feet, and a look-ahead extension starts at the held route's end, which need not
		// be the signal ahead. The kernel's contiguity guard owns that case.
		assertThat(legal(snapshot(perception(signalAheadName = "doB1", velocity = 3.0), origin = "A"))).isNull()
	}

	@Test
	fun `a stopped train with a blank signal ahead has no origin rule`() {
		assertThat(legal(snapshot(perception(signalAheadName = ""), origin = "A"))).isNull()
	}

	// ── facts overload and the standing predicate ───────────────────────────

	@Test
	fun `the facts overload answers like the snapshot overload`() {
		val facts =
			OriginFacts(
				queuedEntryInOutName = null,
				isActive = true,
				frontSectionName = null,
				timetableOriginName = "A",
				signalAheadName = null,
				velocity = 0.0
			)

		assertThat(RouteRequestAdmission.legalOriginsOf(facts, IN_OUTS)).isEqualTo(LegalOrigins.AtEntry("A", null))
	}

	@Test
	fun `standingAtSignalName names the signal ahead of a stopped train only`() {
		assertThat(perception(signalAheadName = "doB1").standingAtSignalName()).isEqualTo("doB1")
		assertThat(perception(signalAheadName = "doB1", velocity = 0.5).standingAtSignalName()).isNull()
		assertThat(perception(signalAheadName = null).standingAtSignalName()).isNull()
		assertThat(perception(signalAheadName = " ").standingAtSignalName()).isNull()
	}

	// ── stopped train with a route set past its signal (Issue #1461 R2) ────────

	/**
	 * Known behaviour, pinned (Issue #1461 R2, the #1456 Q6 correction of 2026-11-27): a train
	 * stands still at `S7` while its held route already runs past `S7` to `N-Lib-2`, and it is not
	 * awaiting an extension. The origin rule holds it to `S7`, so a request from the held route end
	 * is refused, although the NEXT SECTION line may offer that hop until the train moves. It is
	 * transient in V1 (the cleared signal starts the train at the next integration step), and V2
	 * `set_route` (no `from`) removes it. A change to this assertion needs a traffic-simulation-expert
	 * ruling.
	 */
	@Test
	fun `a stopped train with its route set past its signal is held to it - known behaviour until V2 set_route`() {
		val facts =
			OriginFacts(
				queuedEntryInOutName = null,
				isActive = true,
				frontSectionName = "k-S_60_4-S7",
				timetableOriginName = "S-Vin-1",
				signalAheadName = "S7",
				velocity = 0.0
			)

		val rule = RouteRequestAdmission.legalOriginsOf(facts, PRAHA_IN_OUTS)

		assertThat(rule).isEqualTo(LegalOrigins.AtSignal("S7"))
		assertThat(checkNotNull(rule).accepts("S7")).isTrue()
		assertThat(rule.accepts("N-Lib-2")).isFalse()
	}

	// ── target guard: admits (Issue #1461 R1 (a), Praha seed 1 Train #8) ──────

	/** The candidates Praha's home signal `S_60_4` lists, in the interlocking's search order. */
	private fun x(
		s6: Boolean = false,
		s7: Boolean = true,
		s3: Boolean = true
	) = listOf(
		semaphoreCandidate("S3", s3),
		semaphoreCandidate("S2", true),
		semaphoreCandidate("S6", s6),
		semaphoreCandidate("S7", s7)
	)

	private fun train8Input(
		candidates: List<CandidateTarget>,
		towardSemaphoreName: String = X,
		destinationReachableVia: Set<String> = setOf("S6", "S7"),
		destinationName: String = "N-Lib-2",
		destinationWaitSeconds: Double? = null,
		awaitingRouteExtension: Boolean = false,
		heldRouteEndName: String? = null
	) = BlockInputObservation(
		blockId = "k-$towardSemaphoreName",
		towardSemaphoreName = towardSemaphoreName,
		state = if (awaitingRouteExtension) TrackFacility.State.OCCUPIED else TrackFacility.State.RESERVED,
		ownerTrainId = TRAIN_8,
		isApproachingThisInput = awaitingRouteExtension,
		pathSetUpTowardThisInput = !awaitingRouteExtension,
		pathAlreadyExtendedBeyond = awaitingRouteExtension,
		awaitingRouteExtension = awaitingRouteExtension,
		candidateTargets = candidates,
		heldRouteEndName = heldRouteEndName,
		destinationName = destinationName,
		destinationWaitSeconds = destinationWaitSeconds,
		destinationReachableVia = destinationReachableVia
	)

	private fun admits(
		input: BlockInputObservation,
		to: String,
		from: String = input.towardSemaphoreName
	) = RouteRequestAdmission.admits(listOf(input), emptyList(), TRAIN_8, from, to)

	@Test
	fun `case 1 - a signal away from the own exit is refused while one toward it is available`() {
		val input = train8Input(x(s6 = false, s7 = true))

		val refusal = admits(input, to = "S3")

		assertThat(refusal).isNotNull()
		assertThat(refusal!!.denial.code).isEqualTo(DenialCode.TARGET_NOT_TOWARD_OWN_EXIT)
		assertThat(refusal.denial.alternatives).isEqualTo(listOf("S7"))
		assertThat(refusal.pick).isEqualTo("S7")
		assertThat(admits(input, to = "S7")).isNull()
		assertThat(input.chosenTargetName()).isEqualTo("S7")
		assertThat(ReservationTargetPolicy.eligibleTarget(input)).isEqualTo("S7")
	}

	@Test
	fun `case 1 all free - S3 is refused naming S6 and the other platform toward the exit is admitted`() {
		val input = train8Input(x(s6 = true, s7 = true))

		val refusal = admits(input, to = "S3")

		assertThat(refusal?.denial?.code).isEqualTo(DenialCode.TARGET_NOT_TOWARD_OWN_EXIT)
		assertThat(refusal!!.denial.alternatives).isEqualTo(listOf("S6"))
		assertThat(ReservationTargetPolicy.eligibleTarget(input)).isEqualTo("S6")
		assertThat(admits(input, to = "S6")).isNull()
		assertThat(admits(input, to = "S7")).isNull()
	}

	@Test
	fun `case 2 - with no signal toward the own exit available every listed signal is admitted`() {
		val input = train8Input(x(s6 = false, s7 = false))

		assertThat(admits(input, to = "S3")).isNull()
		assertThat(input.chosenTargetName()).isEqualTo("S3")
		assertThat(admits(input, to = "S7")).isNull()
	}

	/** Praha's exit signal `S12` lists the two exits `S-Vin-2` and `S-Vin-1` one section ahead. */
	private fun s12Input(waitSeconds: Double?) =
		train8Input(
			candidates = listOf(inOutCandidate("S-Vin-2", true), inOutCandidate("S-Vin-1", false)),
			towardSemaphoreName = "S12",
			destinationReachableVia = emptySet(),
			destinationName = "S-Vin-1",
			destinationWaitSeconds = waitSeconds
		)

	/** The `S12` input of a train that still awaits its planned departure (Issue #1590). */
	private fun dwellingS12Input() = s12Input(0.0).copy(ownerAwaitsPlannedDeparture = true, ownerReadySecond = 120.0)

	@Test
	fun `case 3 - another exit is refused while the train holds out for its own exit`() {
		listOf(0.0, ReservationTargetPolicy.OWN_EXIT_WAIT_BOUND_SECONDS - 0.001).forEach { wait ->
			val input = s12Input(wait)

			val refusal = admits(input, to = "S-Vin-2")

			assertThat(refusal?.denial?.code, name = "code at $wait s").isEqualTo(DenialCode.HOLDING_FOR_OWN_EXIT)
			assertThat(refusal!!.denial.detail, name = "detail at $wait s").contains("120")
			assertThat(input.chosenTargetName(), name = "pick at $wait s").isNull()
		}
	}

	@Test
	fun `case 3 - at the wait bound or with no measured wait the other exit is admitted`() {
		listOf(ReservationTargetPolicy.OWN_EXIT_WAIT_BOUND_SECONDS, null).forEach { wait ->
			val input = s12Input(wait)

			assertThat(admits(input, to = "S-Vin-2"), name = "verdict at $wait").isNull()
			assertThat(input.chosenTargetName(), name = "pick at $wait").isEqualTo("S-Vin-2")
		}
	}

	@Test
	fun `case 4 - a signal is refused while the own exit is available`() {
		val input =
			train8Input(
				candidates = listOf(inOutCandidate("N-Lib-2", true), semaphoreCandidate("S7", true)),
				destinationReachableVia = emptySet()
			)

		val refusal = admits(input, to = "S7")

		assertThat(refusal?.denial?.code).isEqualTo(DenialCode.TARGET_NOT_TOWARD_OWN_EXIT)
		assertThat(refusal!!.denial.alternatives).isEqualTo(listOf("N-Lib-2"))
		assertThat(admits(input, to = "N-Lib-2")).isNull()
	}

	@Test
	fun `case 5 - awaiting an extension the destination guard is inert because the shell gives no reachable set`() {
		val input =
			train8Input(
				candidates = x(s6 = false, s7 = true),
				destinationReachableVia = emptySet(),
				awaitingRouteExtension = true,
				heldRouteEndName = "S_60_4"
			)

		assertThat(admits(input, to = "S3")).isNull()
	}

	@Test
	fun `case 6 - inert when no input of the train faces from`() {
		val input = train8Input(x())

		assertThat(admits(input, to = "S15", from = "S9")).isNull()
		assertThat(RouteRequestAdmission.admits(listOf(input), emptyList(), "Train #2", X, "S15")).isNull()
	}

	@Test
	fun `case 6 - a target that is not a candidate is refused as not the next section before the destination guard`() {
		val input = train8Input(x(s6 = false, s7 = true), towardSemaphoreName = "S9")

		val refusal = admits(input, to = "S15")

		assertThat(refusal?.denial?.code).isEqualTo(DenialCode.TARGET_NOT_NEXT_SECTION)
		assertThat(refusal!!.pick).isEqualTo("S7")
		assertThat(refusal.denial.alternatives).isEqualTo(listOf("S7"))
		assertThat(refusal.ahead).isEqualTo(listOf("S2", "S3", "S6", "S7"))
	}

	@Test
	fun `a not-next-section refusal without an eligible pick lists the sections ahead`() {
		val noPick = train8Input(x().map { it.copy(available = false) })

		val refusal = admits(noPick, to = "S15")

		assertThat(refusal!!.pick).isNull()
		assertThat(refusal.denial.alternatives).isEqualTo(listOf("S2", "S3", "S6", "S7"))
	}

	// ── target guard: the planned dwell (Issue #1590, Copilot round) ───────────

	/**
	 * Issue #1590 (Copilot review round): the dwell-only refusal the dispatcher callers run before their
	 * scope/target filters — those skip InOut targets and EndToEnd requests, which would otherwise bypass
	 * verdict 1a of [RouteRequestAdmission.admits]: a dwelling train could request its own exit InOut and
	 * reserve ahead of its track before its ready second.
	 */
	@Test
	fun `the dwell-only refusal refuses an InOut target the next-section rule would never see`() {
		val input = dwellingS12Input()

		val refusal = RouteRequestAdmission.dwellingRefusal(listOf(input), emptyList(), TRAIN_8, "S12", "S-Vin-1")

		assertThat(refusal?.denial?.code).isEqualTo(DenialCode.TRAIN_DWELLING)
		assertThat(refusal!!.denial.detail).isEqualTo(
			"Train #8 awaits its planned departure at 'S12' until second 120; no route to 'S-Vin-1' is set before then"
		)
		assertThat(refusal.denial.alternatives).isEmpty()
		assertThat(refusal.pick).isNull()
		assertThat(refusal.ahead).isEqualTo(listOf("S-Vin-1", "S-Vin-2"))
	}

	@Test
	fun `the dwell-only refusal is inert without a dwelling input facing the origin`() {
		val dwelling = dwellingS12Input()

		// The ready second has passed: the callers fall through to their own rules.
		assertThat(
			RouteRequestAdmission.dwellingRefusal(listOf(s12Input(0.0)), emptyList(), TRAIN_8, "S12", "S-Vin-1")
		).isNull()
		// Another train's dwell is not this train's.
		assertThat(
			RouteRequestAdmission.dwellingRefusal(listOf(dwelling), emptyList(), "Train #2", "S12", "S-Vin-1")
		).isNull()
		// The input must face the origin signal.
		assertThat(
			RouteRequestAdmission.dwellingRefusal(listOf(dwelling), emptyList(), TRAIN_8, "S11", "S-Vin-1")
		).isNull()
		// Verdict 1a still needs a candidate list: an input without one stays inert (no comparison possible).
		assertThat(
			RouteRequestAdmission
				.dwellingRefusal(listOf(dwelling.copy(candidateTargets = emptyList())), emptyList(), TRAIN_8, "S12", "S-Vin-1")
		).isNull()
	}

	@Test
	fun `the dwell-only refusal reads the outer inputs too`() {
		val input = dwellingS12Input()

		val refusal = RouteRequestAdmission.dwellingRefusal(emptyList(), listOf(input), TRAIN_8, "S12", "S-Vin-1")

		assertThat(refusal?.denial?.code).isEqualTo(DenialCode.TRAIN_DWELLING)
	}

	/** The verdict 1a of `admits` precedes the candidacy checks, an InOut target included. */
	@Test
	fun `admits refuses a dwelling train even for its own listed exit`() {
		val input = dwellingS12Input()

		val refusal = admits(input, to = "S-Vin-2")

		assertThat(refusal?.denial?.code).isEqualTo(DenialCode.TRAIN_DWELLING)
		assertThat(refusal!!.denial.detail).contains("until second 120")
	}

	// Issue #1655 (traffic-simulation-expert ruling on #1591, section 2): while a planned train holds out for a station
	// track that reaches its own exit (every such track busy), a request to a track that cannot reach it is refused
	// with the WAIT code HOLDING_FOR_OWN_EXIT, so the request guard and the pick read one predicate.

	/** Train #8 at `S_60_4` with planned track `S7`; `S6` and `S7` reach its exit, both busy. */
	private fun plannedHoldingInput(
		plannedVia: Set<String> = setOf("S7"),
		tooShortVia: Set<String> = emptySet()
	) = train8Input(x(s6 = false, s7 = false)).copy(plannedVia = plannedVia, tooShortVia = tooShortVia)

	@Test
	fun `case 7 - a track that cannot reach the own exit is refused while the planned train waits for one that can`() {
		val input = plannedHoldingInput()

		val refusal = admits(input, to = "S3")

		assertThat(refusal?.denial?.code, name = "code").isEqualTo(DenialCode.HOLDING_FOR_OWN_EXIT)
		val denial = refusal!!.denial
		assertThat(denial.code.denialClass, name = "class").isEqualTo(DenialClass.WAIT)
		assertThat(refusal.pick, name = "pick").isNull()
		assertThat(refusal.heldForReachingTrack, name = "held for a reaching track").isTrue()
		assertThat(refusal.denial.alternatives, name = "alternatives").isEqualTo(listOf("S6", "S7"))
		assertThat(refusal.denial.detail, name = "detail").contains("N-Lib-2")
		assertThat(ReservationTargetPolicy.eligibleTarget(input), name = "pick").isNull()
		assertThat(admits(input, to = "S2"), name = "S2").isNotNull()
	}

	@Test
	fun `case 7 - a busy track that reaches the own exit is admitted for the kernel to answer`() {
		assertThat(admits(plannedHoldingInput(), to = "S6")).isNull()
		assertThat(admits(plannedHoldingInput(), to = "S7")).isNull()
	}

	@Test
	fun `case 7 - a too-short track is not named as the busy reaching alternative`() {
		val input = plannedHoldingInput(tooShortVia = setOf("S6"))

		val refusal = admits(input, to = "S3")

		assertThat(checkNotNull(refusal).heldForReachingTrack, name = "held for a reaching track").isTrue()
		assertThat(refusal.denial.alternatives, name = "alternatives").isEqualTo(listOf("S7"))
	}

	@Test
	fun `case 7 - a train without a planned track keeps the case 2 verdict`() {
		val input = plannedHoldingInput(plannedVia = emptySet())

		assertThat(admits(input, to = "S3")).isNull()
		assertThat(ReservationTargetPolicy.eligibleTarget(input)).isEqualTo("S3")
	}
}
