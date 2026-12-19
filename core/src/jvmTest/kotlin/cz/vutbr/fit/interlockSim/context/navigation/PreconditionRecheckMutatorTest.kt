/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.10 (#1465): each mutator that runs between snapshot N and drain D, seen by the re-check.
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.TrackOccupant
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.denial.GeometricReason
import cz.vutbr.fit.interlockSim.testutil.DRAINED_AT_TICK
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.PLANNED_AT_TICK
import cz.vutbr.fit.interlockSim.testutil.commitStateOf
import cz.vutbr.fit.interlockSim.testutil.passAndRelease
import cz.vutbr.fit.interlockSim.testutil.plannedRouteOf
import cz.vutbr.fit.interlockSim.testutil.preconditionFromTwin
import cz.vutbr.fit.interlockSim.testutil.separatorNamed
import cz.vutbr.fit.interlockSim.util.sectionIdsOf
import cz.vutbr.fit.interlockSim.util.switchesByStableName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The kernel re-check of a planned route (Issue #1465, ruling R2), one test per mutator class of the issue.
 * Each mutator runs through its production symbol between building the precondition (N) and the call (D).
 * A mutator that breaks a condition the plan needs gets a refusal naming the changed element; a mutator
 * that only frees what the plan needs gets a commit equal to today's null-precondition commit on a twin
 * context brought into the same state -- the proof that the re-check reads D, not N.
 *
 * `vyhybna.xml`: `A -kA- zA - vA - doA1 -k1- doB1 - vB - zB -kB- B`, the second track `doA2 -k2- doB2`.
 */
@Tag("integration-test")
class PreconditionRecheckMutatorTest : ReservationExpiryTestBase() {
	private val registryOf = { ctx: DefaultSimulationContext -> ctx.scope.get<PathReservationRegistry>() }

	private fun serviceOf(ctx: DefaultSimulationContext) = ctx.getRoutingServices().getPathReservationService()

	/** A plan for [trainId] from [from] to [to], built on a fresh twin after [twinSetUp], resolved here. */
	private fun plan(
		trainId: String,
		from: String,
		to: String,
		twinSetUp: (DefaultSimulationContext) -> Unit = {}
	): PlannedRoute {
		val twin = loadVyhybnaContext().tracked()
		twinSetUp(twin)
		return plannedRouteOf(simulationContext, trainId, from, to, preconditionFromTwin(twin, trainId, from, to))
	}

	private fun reservePlanned(
		trainId: String,
		from: String,
		to: String,
		planned: PlannedRoute
	) = service.reservePlannedPath(
		trainId,
		separatorNamed(simulationContext, from),
		separatorNamed(simulationContext, to),
		planned
	)

	private fun sectionId(
		first: String,
		second: String
	) = sectionIdsOf(simulationContext).getValue(blockBetween(first, second))

	private fun switchIn(
		ctx: DefaultSimulationContext,
		name: String
	): DynamicRailSwitch =
		ctx
			.getRailWayNetGrid()
			.switchesByStableName()
			.single { it.first == name }
			.second

	/** [ctx]'s [trainId] reserves [from] -> [to] with today's path; the grant is required. */
	private fun reserve(
		ctx: DefaultSimulationContext,
		trainId: String,
		from: String,
		to: String
	): List<DynamicTrackBlock> {
		val result = serviceOf(ctx).reservePath(trainId, separatorNamed(ctx, from), separatorNamed(ctx, to))
		check(result is PathReservationService.ReservationResult.Success) { "$trainId $from -> $to: $result" }
		return result.reservedBlocks
	}

	/** The tail of [trainId] passes and releases each of its blocks: `Train.Tail.separatorAction`'s path. */
	private fun tailClears(
		ctx: DefaultSimulationContext,
		trainId: String
	) = registryOf(ctx).getBlocks(trainId).toList().forEach { serviceOf(ctx).passAndRelease(trainId, it) }

	/**
	 * [result] is a grant, and today's null-precondition request on a twin brought into the same state by
	 * [mutate] grants the same blocks and leaves the same railway state (ruling R4).
	 */
	private fun assertCommitsLikeNullPath(
		result: PathReservationService.ReservationResult,
		trainId: String,
		from: String,
		to: String,
		mutate: (DefaultSimulationContext) -> Unit
	) {
		assertThat(result).isInstanceOf<PathReservationService.ReservationResult.Success>()
		val twin = loadVyhybnaContext().tracked()
		mutate(twin)
		val expected = reserve(twin, trainId, from, to)
		val ids = sectionIdsOf(simulationContext)
		val twinIds = sectionIdsOf(twin)
		assertThat((result as PathReservationService.ReservationResult.Success).reservedBlocks.map { ids.getValue(it) })
			.isEqualTo(expected.map { twinIds.getValue(it) })
		assertThat(commitStateOf(simulationContext, trainId)).isEqualTo(commitStateOf(twin, trainId))
	}

	private fun assertRefused(
		result: PathReservationService.ReservationResult,
		change: PreconditionChange
	): PathReservationService.ReservationResult.PreconditionChanged {
		assertThat(result).isInstanceOf<PathReservationService.ReservationResult.PreconditionChanged>()
		val refused = result as PathReservationService.ReservationResult.PreconditionChanged
		assertThat(refused.snapshotTick).isEqualTo(PLANNED_AT_TICK)
		assertThat(refused.drainTick).isEqualTo(DRAINED_AT_TICK)
		assertThat(refused.change).isEqualTo(change)
		return refused
	}

	// ── Train physics: a train moves on ──

	@Test
	fun trainMovesOnPastOriginRefusesWithOrigin() {
		val planned = plan("T", "doB1", "B") { reserve(it, "T", "zA", "doB1") }
		// The train runs on to the exit: it holds doB1 -> B too, its tail clears every block behind it,
		// and it stands on kB, which doB1 does not bound.
		val route = reserve(simulationContext, "T", "zA", "doB1") + reserve(simulationContext, "T", "doB1", "B")
		route.dropLast(1).forEach { service.passAndRelease("T", it) }
		route.last().enter(FakeTrackOccupant("T"))

		val result = reservePlanned("T", "doB1", "B", planned)

		val refused = assertRefused(result, PreconditionChange(PreconditionChangeKind.ORIGIN, "doB1"))
		assertThat(refused.reason).isEqualTo(
			"Precondition changed between tick 7 and tick 9: route origin 'doB1' is no longer contiguous with train 'T'"
		)
	}

	/** A train on the track whose kinematic reading (distance to its next signal) the test moves by hand. */
	private class MovingOccupant(
		override val name: String,
		var reading: Double
	) : TrackOccupant {
		override fun distanceToSemaphore(): Double = reading

		override fun nextSemaphore(): OrientedPathSeparator? = null
	}

	@Test
	fun kinematicsAloneDoNotRefuse() {
		val planned = plan("T", "doB1", "B") { reserve(it, "T", "zA", "doB1") }
		// T runs on its route up to the origin block k1, whose end is the planned origin doB1, then only its
		// speed and its position within k1 change: no block, switch or signal changes.
		val mutate = { ctx: DefaultSimulationContext ->
			val route = reserve(ctx, "T", "zA", "doB1")
			route.dropLast(1).forEach { serviceOf(ctx).passAndRelease("T", it) }
			val occupant = MovingOccupant("T", reading = 120.0)
			route.last().enter(occupant)
			occupant.reading = 40.0
		}
		mutate(simulationContext)

		assertCommitsLikeNullPath(reservePlanned("T", "doB1", "B", planned), "T", "doB1", "B", mutate)
	}

	// ── Train.Tail.separatorAction ──

	@Test
	fun tailSeparatorActionFreesPlannedSectionAndCommits() {
		val planned = plan("T", "zA", "doB1")
		val mutate = { ctx: DefaultSimulationContext ->
			reserve(ctx, "X", "zA", "doB1")
			tailClears(ctx, "X")
		}
		mutate(simulationContext)

		assertCommitsLikeNullPath(reservePlanned("T", "zA", "doB1", planned), "T", "zA", "doB1", mutate)
	}

	@Test
	fun sectionFreedThenTakenByAnotherTrainRefusesWithSection() {
		val planned = plan("T", "zA", "doB1")
		reserve(simulationContext, "X", "zA", "doB1")
		tailClears(simulationContext, "X")
		reserve(simulationContext, "C", "zA", "doB1")

		val result = reservePlanned("T", "zA", "doB1", planned)

		val refused =
			assertRefused(result, PreconditionChange(PreconditionChangeKind.SECTION, sectionId("zA", "vA"), holder = "C"))
		assertThat(refused.reason).isEqualTo(
			"Precondition changed between tick 7 and tick 9: section ${sectionId("zA", "vA")} is held by train 'C'"
		)
		assertThat(registry.getBlocks("T")).isEmpty()
		assertThat(registry.getPathInfo("T")).isNull()
	}

	// ── Reservation expiry, phases 1 and 2; the approach-lock deferral ──

	@Test
	fun expiryPhase1FreesForeignHoldingAtEntryAndCommits() {
		val planned = plan("T", "A", "B")
		lateinit var result: PathReservationService.ReservationResult
		atSimTimes(
			0.0 to {
				val blocks = reserve(simulationContext, "X", "A", "B")
				// No proceed aspect at the head, so nothing is approach-locked.
				(blocks.first().reservedFrom as DynamicInOut)
					.inSemaphore.signal = Signal.STOP
			},
			// The entry's own expiry trigger frees X's stale holding before the re-check reads it.
			TTL to { result = reservePlanned("T", "A", "B", planned) }
		)

		assertThat(result).isInstanceOf<PathReservationService.ReservationResult.Success>()
		assertThat(registry.getBlocks("X")).isEmpty()
		assertThat(registry.getBlocks("T").map { sectionIdsOf(simulationContext).getValue(it) })
			.isEqualTo(planned.sections.map { it.sectionId }.distinct())
	}

	@Test
	fun approachLockDeferralPendingRefusesWithSection() {
		val planned = plan("T", "A", "B")
		lateinit var result: PathReservationService.ReservationResult
		atSimTimes(
			0.0 to { reserve(simulationContext, "X", "A", "B") },
			// The proceed aspect at the head defers the head block: it stays X's for the booking window.
			TTL to { result = reservePlanned("T", "A", "B", planned) }
		)

		assertRefused(result, PreconditionChange(PreconditionChangeKind.SECTION, sectionId("A", "zA"), holder = "X"))
	}

	@Test
	fun approachLockDeferralTimeoutFreesSectionAndCommits() {
		val planned = plan("T", "A", "B")
		lateinit var result: PathReservationService.ReservationResult
		atSimTimes(
			0.0 to { reserve(simulationContext, "X", "A", "B") },
			TTL to { service.expireStaleReservations() },
			// The booking window has closed: the entry's own expiry frees the deferred head.
			PAST_TTL to { result = reservePlanned("T", "A", "B", planned) }
		)

		assertThat(result).isInstanceOf<PathReservationService.ReservationResult.Success>()
		assertThat(registry.getBlocks("X")).isEmpty()
	}

	@Test
	fun expiryPhase2TrimsOwnTailAndRefusesWithOrigin() {
		val planned = plan("T", "doB1", "B") { reserve(it, "T", "A", "doB1") }
		val kA = blockBetween("A", "zA")
		lateinit var result: PathReservationService.ReservationResult
		lateinit var heldBeforeCall: List<DynamicTrackBlock>
		val ticks =
			generateSequence(2.0) { it + 2.0 }
				.takeWhile { it <= TTL + 4.0 }
				.map { at ->
					at to {
						service.expireStaleReservations()
						Unit
					}
				}.toList()
		atSimTimes(
			0.0 to {
				reserve(simulationContext, "T", "A", "doB1")
				// The train stands on kA and makes no progress: its RESERVED tail expires (phase 2).
				kA.enter(FakeTrackOccupant("T"))
			},
			*ticks.toTypedArray(),
			(TTL + 5.0) to {
				heldBeforeCall = registry.getBlocks("T").toList()
				result = reservePlanned("T", "doB1", "B", planned)
			}
		)

		assertThat(heldBeforeCall).containsExactly(kA)
		assertRefused(result, PreconditionChange(PreconditionChangeKind.ORIGIN, "doB1"))
	}

	// ── SwitchConfigurator.reclaimStaleForeignSwitchOwnership, releaseOrphanSwitchLocks ──

	/** The position [planned] needs for switch [name]. */
	private fun required(
		planned: PlannedRoute,
		name: String
	): RailSwitch.Conf = planned.switches.single { it.switchName == name }.conf

	/** Throw switch [name] of [ctx] to the position other than [needed] and lock it there. */
	private fun lockAgainst(
		ctx: DefaultSimulationContext,
		name: String,
		needed: RailSwitch.Conf
	) {
		val sw = switchIn(ctx, name)
		if (sw.conf == needed) sw.changeConf()
		sw.lock()
	}

	@Test
	fun staleForeignSwitchClaimCountsAsFreeAndCommits() {
		val planned = plan("T", "zA", "doB1")
		val needed = required(planned, "vA")
		val mutate = { ctx: DefaultSimulationContext ->
			// A claim born stale: X holds no block the switch bounds.
			lockAgainst(ctx, "vA", needed)
			registryOf(ctx).registerSwitches("X", listOf(switchIn(ctx, "vA")))
		}
		mutate(simulationContext)
		assertThat(registry.isStaleSwitchOwnership(switchIn(simulationContext, "vA"))).isEqualTo(true)

		assertCommitsLikeNullPath(reservePlanned("T", "zA", "doB1", planned), "T", "zA", "doB1", mutate)
	}

	@Test
	fun orphanSwitchLockCountsAsFreeAndCommits() {
		val planned = plan("T", "zA", "doB1")
		val needed = required(planned, "vA")
		val mutate = { ctx: DefaultSimulationContext -> lockAgainst(ctx, "vA", needed) }
		mutate(simulationContext)

		assertCommitsLikeNullPath(reservePlanned("T", "zA", "doB1", planned), "T", "zA", "doB1", mutate)
	}

	@Test
	fun liveForeignSwitchClaimRefusesWithSwitch() {
		val planned = plan("T", "zA", "doB1")
		val needed = required(planned, "vA")
		// X holds vA -> doA2, a block the switch bounds, so its claim is live.
		val xBlock = blockBetween("vA", "doA2")
		registry.registerAtomic("X", listOf(xBlock))
		lockAgainst(simulationContext, "vA", needed)
		registry.registerSwitches("X", listOf(switchIn(simulationContext, "vA")))
		val held = switchIn(simulationContext, "vA").conf

		val result = reservePlanned("T", "zA", "doB1", planned)

		val refused =
			assertRefused(
				result,
				PreconditionChange(PreconditionChangeKind.SWITCH, "vA", holder = "X", held = held, required = needed)
			)
		assertThat(refused.reason).isEqualTo(
			"Precondition changed between tick 7 and tick 9: switch vA is claimed by train 'X' in $held; " +
				"the route needs $needed"
		)
	}

	@Test
	fun ownLockInOtherPositionRefusesWithSwitch() {
		val planned = plan("T", "zA", "doB2")
		val needed = required(planned, "vA")
		// T itself holds zA -> doB1, which locks vA in the other position.
		reserve(simulationContext, "T", "zA", "doB1")
		val held = switchIn(simulationContext, "vA").conf

		val result = reservePlanned("T", "zA", "doB2", planned)

		val refused =
			assertRefused(
				result,
				PreconditionChange(PreconditionChangeKind.SWITCH, "vA", holder = null, held = held, required = needed)
			)
		assertThat(refused.reason).isEqualTo(
			"Precondition changed between tick 7 and tick 9: switch vA is locked in $held; the route needs $needed"
		)
	}

	@Test
	fun freeSwitchInOtherPositionCommits() {
		val planned = plan("T", "zA", "doB1")
		val needed = required(planned, "vA")
		val mutate = { ctx: DefaultSimulationContext ->
			val sw = switchIn(ctx, "vA")
			if (sw.conf == needed) sw.changeConf()
		}
		mutate(simulationContext)

		assertCommitsLikeNullPath(reservePlanned("T", "zA", "doB1", planned), "T", "zA", "doB1", mutate)
	}

	// ── Generator.placeTrain: the placed train's InOutWorker entry reservation ──

	@Test
	fun generatorPlacedTrainTakesPlannedSectionRefuses() {
		val planned = plan("T", "A", "B")
		val entry =
			serviceOf(simulationContext).reservePathToAnyNextSemaphore(
				"N",
				separatorNamed(simulationContext, "A") as OrientedPathSeparator
			)
		assertThat(entry).isInstanceOf<PathReservationService.ReservationResult.Success>()

		val result = reservePlanned("T", "A", "B", planned)

		assertRefused(result, PreconditionChange(PreconditionChangeKind.SECTION, sectionId("A", "zA"), holder = "N"))
	}

	// ── RouteReleaser.unregister: a train exits ──

	@Test
	fun otherTrainExitFreesPlannedSectionAndSwitchAndCommits() {
		val planned = plan("T", "zA", "doB1")
		val mutate = { ctx: DefaultSimulationContext ->
			reserve(ctx, "X", "zA", "doB1")
			serviceOf(ctx).unregister("X")
			Unit
		}
		mutate(simulationContext)

		assertCommitsLikeNullPath(reservePlanned("T", "zA", "doB1", planned), "T", "zA", "doB1", mutate)
	}

	// ── A fresh precondition (AC3) ──

	@Test
	fun freshPreconditionCommitsExactlyLikeNullPrecondition() {
		val planned = plan("T", "zA", "doB1")

		assertCommitsLikeNullPath(reservePlanned("T", "zA", "doB1", planned), "T", "zA", "doB1") {}
	}

	@Test
	fun freshPreconditionOfAnAlreadyOwnedRouteCommitsLikeNullPrecondition() {
		val planned = plan("T", "zA", "doB1") { reserve(it, "T", "zA", "doB1") }
		val mutate = { ctx: DefaultSimulationContext ->
			reserve(ctx, "T", "zA", "doB1")
			Unit
		}
		mutate(simulationContext)

		assertCommitsLikeNullPath(reservePlanned("T", "zA", "doB1", planned), "T", "zA", "doB1", mutate)
	}

	// ── Step 0 guards outrank the re-check (P13, Issue #1465): the re-check reads only what the guards let through ──

	@Test
	fun plannedRequestWithNonOrientedStartStillRefusesGeometricallyImpossible() {
		val planned = plan("T", "zA", "doB1")

		val result =
			service.reservePlannedPath(
				"T",
				// A switch is not a route endpoint: the Step 0 start guard refuses a plan that names one,
				// before the re-check can look at the plan at all.
				switchIn(simulationContext, "vA"),
				separatorNamed(simulationContext, "doB1"),
				planned
			)

		assertThat(result).isInstanceOf<PathReservationService.ReservationResult.GeometricallyImpossible>()
		val refused = result as PathReservationService.ReservationResult.GeometricallyImpossible
		assertThat(refused.failure.reason).isEqualTo(GeometricReason.NON_ORIENTED_ORIGIN)
		assertThat(refused.failure.element).isEqualTo("vA")
		// Refused before the re-check and before anything was reserved, locked or cleared.
		assertThat(registry.getBlocks("T")).isEmpty()
		assertThat(registry.getPathInfo("T")).isNull()
	}
}
