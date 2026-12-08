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
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.EditingContext
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyEvent
import cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyEventType
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
import cz.vutbr.fit.interlockSim.testutil.withMessage
import cz.vutbr.fit.interlockSim.util.Point
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Proves the bypass-rollback in
 * [DefaultPathReservationService.reservePathToAnyNextSemaphore] returns the semaphores it cleared
 * to [Signal.STOP] (Issue #847, SP2c.24 code-review follow-up).
 *
 * ## Why this class loads `parallel-routes.xml`
 *
 * The class reuses the scaffold of [PathReservationServiceTestBase] and overrides
 * `loadTestContext()` to load `parallel-routes.xml` instead of the base's default `vyhybna.xml`.
 * The rollback needs a *reachable alternative route*: `reservePath` must succeed via a path that
 * does not contain the required `next` block. `vyhybna.xml` never produces that shape; a sweep over
 * every (start × adjacent block × blocked/free) combination in it reaches the branch zero times.
 * `parallel-routes.xml` does, because its two genuinely parallel routes between `swA` and `swB`
 * give `reservePath` somewhere else to go when the direct one is taken.
 *
 * ## The defect
 *
 * Every other rollback in the class runs *before* step 2g/2h signal configuration, so a rolled-back
 * candidate has cleared nothing. This one is the exception: it runs after a fully successful
 * `reservePath` has already lit the candidate's signals. Before the fix it released the blocks and
 * left the aspects standing — `sem1` reading S80 over track the interlocking had just returned to
 * FREE, the same evergreen-aspect class of defect #847 fixes on the release paths. That aspect
 * authorises an opposing movement onto track nothing is protecting.
 *
 * ## Since Issue #1390: a seam, because real discovery no longer offers the bypass target
 *
 * The bypass target came from a discovery walk that turned back through a switch, a leg no train can
 * drive. Issue #1390 restricted the walk to switch-legal legs, and no swept fixture reaches the bypass
 * branch any more (the new test below pins that on this fixture). The rollback stays as defence in depth
 * (traffic-simulation-expert ruling), so the rollback tests run on a service built with the
 * [DefaultPathReservationService.nextTargetsOverride] seam that replays the pre-#1390 walk
 * ([preIssue1390Targets]). Everything after the target list is the real service.
 *
 * @since Issue #847 (SP2c.24 — code-review follow-up)
 */
@Tag("integration-test")
@DisplayName("SP2c.24 — the bypass-rollback resets the signals it cleared (#847)")
class BypassRollbackSignalResetTest : PathReservationServiceTestBase() {
	private lateinit var editing: EditingContext

	/**
	 * Builds `parallel-routes.xml` instead of the base's `vyhybna.xml`. The editing context is
	 * consumed by the transformation and closed right after it (the `TestFixtures.loadShunting*`
	 * pattern); the simulation context lives for the test and is closed by `tearDownKoin()`
	 * through the base's `tracked()` -- Issues #1038, #1183.
	 */
	override fun loadTestContext(): DefaultSimulationContext {
		editing = editingContextFactory.createContext(TestFixtures.loadParallelRoutesXml()) as EditingContext
		return editing.use { simulationContextFactory.createContext(it) as DefaultSimulationContext }
	}

	@Test
	@DisplayName("the fixture leaks no context: the editing context is closed, the simulation context is tracked")
	fun setUpClosesTheEditingContextAndTracksTheSimulationContext() {
		assertThat(editing.scope.closed)
			.withMessage("the editing context is consumed by the transformation and must not outlive it")
			.isTrue()
		assertThat(simulationContext.scope.closed)
			.withMessage("the simulation context must stay open for the test body")
			.isFalse()
		assertThat(trackedContextCount)
			.withMessage("the simulation context must be registered for tearDownKoin() to close")
			.isEqualTo(1)
	}

	/** The rollback tests run on the seam service (see the class KDoc); the #1390 pin uses the real one. */
	@BeforeEach
	fun useThePreIssue1390TargetList() {
		realService = service
		service =
			DefaultPathReservationService(
				navigator,
				simulationContext,
				registry,
				pathInfoBuilder,
				routeFinder,
				nextTargetsOverride = ::preIssue1390Targets
			)
	}

	private lateinit var realService: PathReservationService

	@Test
	@DisplayName("Issue #1390: real discovery offers no bypass target; the rear start is refused, nothing reserved")
	fun realDiscoveryOffersNoBypassTarget() {
		val sem1 = semaphoreNamed("sem1")
		val requiredNext = blockBetweenRefs("RailSemaphore:sem1", "RailSwitch:swB")
		requiredNext.setUpPath(sem1, "other-train")
		val events = mutableListOf<BlockOccupancyEvent>()
		realService.addBlockOccupancyListener { event -> if (event.trainId == "train1") events += event }

		val result = realService.reservePathToAnyNextSemaphore("train1", sem1, requiredNext)

		// Before Issue #1390 the walk also offered A here (round the loop through sem2, reached by
		// turning back at swB); that candidate succeeded without `requiredNext` and was rolled back, so
		// the call ended as AllPathsBlocked. Now B is the only target, and sem1 faces west: every route to
		// B leaves sem1 from behind, a permanent Step 1.4 refusal (Issue #1378).
		assertThat(result).isInstanceOf<PathReservationService.ReservationResult.GeometricallyImpossible>()
		assertThat((result as PathReservationService.ReservationResult.GeometricallyImpossible).reason)
			.startsWith("Route origin 'sem1' faces away")
		assertThat(events.map { it.type }).withMessage("no candidate may be reserved at all").isEmpty()
		assertThat(sem1.signal).isEqualTo(Signal.STOP)
	}

	@Test
	@DisplayName("a candidate rolled back for bypassing the required block leaves no proceed aspect standing")
	fun bypassRollbackReturnsItsSemaphoresToStop() {
		val sem1 = semaphoreNamed("sem1")
		// The block on sem1's far side, towards swB. Reserving it for another train is what forces
		// reservePath to reach its target the other way round the loop -- via sem2 -- producing a
		// Success whose blocks do not contain the `next` this call requires, which is exactly the
		// bypass condition.
		val requiredNext = blockBetweenRefs("RailSemaphore:sem1", "RailSwitch:swB")
		requiredNext.setUpPath(sem1, "other-train")

		val result = service.reservePathToAnyNextSemaphore("train1", sem1, requiredNext)

		// The call must fail: every candidate either bypasses the required block (rolled back) or
		// is blocked, and one bypass candidate is permanently geometrically impossible (the
		// sem1 -> swA -> sem2 -> swB -> B path needs swA to join F-to-G, a main-to-branch join
		// that SIMPLE_RIGHT_FALSE cannot make). Which failure class comes back is deliberately not
		// pinned here — this test's concern is the bypass-rollback signal/switch cleanup below,
		// which runs identically regardless. (It is AllPathsBlocked since Issue #937, because not
		// every candidate is geometrically impossible; PathReservationOrientedSeparatorOverloadTest owns that rule.)
		assertThat(result)
			.withMessage("a reservation whose every candidate failed must not report success")
			.isNotInstanceOf<PathReservationService.ReservationResult.Success>()
		assertThat(service.getReservedBlocks("train1"))
			.withMessage("a failed reservation must own no blocks")
			.isEmpty()

		// The regression itself: before the fix sem1 stood at S80 here, authorising a movement onto
		// track that the same call had just released.
		assertThat(sem1.signal)
			.withMessage(
				"sem1 was cleared by the candidate that was then rolled back for bypassing the " +
					"required block; releasing that candidate's track while leaving its aspect at " +
					"proceed authorises a movement the interlocking is no longer protecting"
			).isEqualTo(Signal.STOP)
		assertThat(litSemaphoreNames())
			.withMessage("no reservation survives this call, so no proceed aspect may either")
			.isEmpty()
	}

	/**
	 * Issue #961: unlike every other rollback, the bypass rollback undoes a candidate whose `reservePath`
	 * SUCCEEDED, and that success already announced its blocks as reserved. Each of those blocks must be
	 * announced as released too, exactly once, or the counters the metrics and the conflict and collision
	 * detectors keep from these events never return to zero (Issue #1081). The rollback also leaves no
	 * registry entry and no stale switch ownership behind.
	 */
	@Test
	@DisplayName("a rolled-back bypass candidate publishes one release for every reserve it published")
	fun bypassRollbackBalancesItsReservationEvents() {
		val registry: PathReservationRegistry = simulationContext.scope.get()
		val sem1 = semaphoreNamed("sem1")
		val requiredNext = blockBetweenRefs("RailSemaphore:sem1", "RailSwitch:swB")
		requiredNext.setUpPath(sem1, "other-train")
		val events = mutableListOf<BlockOccupancyEvent>()
		service.addBlockOccupancyListener { event -> if (event.trainId == "train1") events += event }

		service.reservePathToAnyNextSemaphore("train1", sem1, requiredNext)

		val reserved = events.filter { it.type == BlockOccupancyEventType.BLOCK_RESERVED }.map { it.block }
		val released = events.filter { it.type == BlockOccupancyEventType.BLOCK_RELEASED }.map { it.block }
		assertThat(reserved)
			.withMessage("the bypass candidate must have been reserved and announced, or this test is vacuous")
			.isNotEmpty()
		assertThat(released.sortedBy { it.hashCode() })
			.withMessage("every block announced as reserved must be announced as released exactly once")
			.isEqualTo(reserved.sortedBy { it.hashCode() })
		reserved.forEach { block ->
			assertThat(registry.getOwner(block)).withMessage("owner of rolled-back block $block").isNull()
		}
		assertThat(registry.getSwitches("train1")).withMessage("switch ownership after the rollback").isEmpty()
	}

	/**
	 * Issue #1546: the bypass rollback frees each block through the internal
	 * [DefaultPathReservationService.blockRollbackStep], and announces a release only when that step
	 * really removed the block from the train. A block the train no longer owns when its turn comes
	 * (here freed by a listener of the first release, after the route was withdrawn) is refused by the
	 * step, so no second release is announced for it; every other block is released exactly once.
	 */
	@Test
	@DisplayName("a bypass rollback announces no release for a block the train no longer owns")
	fun bypassRollbackAnnouncesNoReleaseForABlockTheTrainNoLongerOwns() {
		val registry: PathReservationRegistry = simulationContext.scope.get()
		val sem1 = semaphoreNamed("sem1")
		val requiredNext = blockBetweenRefs("RailSemaphore:sem1", "RailSwitch:swB")
		requiredNext.setUpPath(sem1, "other-train")
		val events = mutableListOf<BlockOccupancyEvent>()
		var freedEarly: DynamicTrackBlock? = null
		service.addBlockOccupancyListener { event ->
			if (event.trainId != "train1") return@addBlockOccupancyListener
			events += event
			if (event.type == BlockOccupancyEventType.BLOCK_RELEASED && freedEarly == null) {
				// The first release: free one more block of this candidate behind the rollback's back.
				val other = registry.getBlocks("train1").firstOrNull { it != event.block }
				if (other != null) {
					other.reservedFrom?.let { other.cancelPathSetup(it) }
					assertThat(registry.unregisterBlock("train1", other)).withMessage("freeing $other early").isTrue()
					freedEarly = other
				}
			}
		}

		service.reservePathToAnyNextSemaphore("train1", sem1, requiredNext)

		val reserved = events.filter { it.type == BlockOccupancyEventType.BLOCK_RESERVED }.map { it.block }
		val released = events.filter { it.type == BlockOccupancyEventType.BLOCK_RELEASED }.map { it.block }
		val early = freedEarly
		assertThat(early)
			.withMessage("a second block must have been freed early, or this test is vacuous")
			.isNotNull()
		assertThat(released)
			.withMessage("the rollback must announce no release for the block it no longer owned")
			.doesNotContain(early)
		assertThat(released.sortedBy { it.hashCode() })
			.withMessage("every other block announced as reserved is announced as released exactly once")
			.isEqualTo((reserved - setOfNotNull(early)).sortedBy { it.hashCode() })
		reserved.forEach { block ->
			assertThat(registry.getOwner(block)).withMessage("owner of rolled-back block $block").isNull()
		}
	}

	/**
	 * Issue #1469 (ruling R1 (f)): the bypass rollback undoes a commit that already opened a route, so it
	 * withdraws that route and gives its id back: no route is left, and the next commit gets id 1 -- the
	 * rolled-back try used none.
	 */
	@Test
	@DisplayName("a rolled-back bypass candidate withdraws its route id")
	fun bypassRollbackWithdrawsItsId() {
		val registry: PathReservationRegistry = simulationContext.scope.get()
		val sem1 = semaphoreNamed("sem1")
		val requiredNext = blockBetweenRefs("RailSemaphore:sem1", "RailSwitch:swB")
		requiredNext.setUpPath(sem1, "other-train")
		val reserved = mutableListOf<BlockOccupancyEvent>()
		service.addBlockOccupancyListener { event ->
			if (event.trainId == "train1" && event.type == BlockOccupancyEventType.BLOCK_RESERVED) reserved += event
		}

		service.reservePathToAnyNextSemaphore("train1", sem1, requiredNext)

		assertThat(reserved)
			.withMessage("the bypass candidate must have been committed, or this test is vacuous")
			.isNotEmpty()
		assertThat(registry.heldRoutes()).withMessage("live routes after the rollback").isEmpty()
		val probe =
			simulationContext
				.getGraph()
				.values()
				.filterIsInstance<DynamicTrackBlock>()
				.first { registry.getOwner(it) == null && it.getState() == TrackFacility.State.FREE }
		registry.registerAtomic("probe", listOf(probe))
		assertThat(registry.openRoute("probe", sem1, sem1, listOf(probe)))
			.withMessage("the id the next commit gets")
			.isEqualTo(1L)
	}

	@Test
	@DisplayName("the rollback resets only its own candidate's signals, not a live reservation's")
	fun bypassRollbackLeavesAPreExistingReservationLit() {
		// The reason the fix resets the before/after delta rather than the train's whole cleared
		// set: a mid-journey train can hold a live reservation while a further hop is attempted and
		// rolled back. Dropping that reservation's aspect to STOP would strand a train already
		// running against it.
		// Westbound (Issue #1064): a first hop must end at a signal facing the train. sem1 faces west,
		// so a train from B can be routed to it; a train from A could not (G8 refuses A -> sem1).
		// The bypass shape is the mirror image of the eastbound tests above: the block on sem1's far
		// side, towards swA, is taken, and the route must go round the loop through sem2 instead.
		val entry = inOutNamed("B")
		val firstHop = service.reservePath("train1", entry, semaphoreNamed("sem1"))
		assertThat(firstHop).isInstanceOf<PathReservationService.ReservationResult.Success>()
		firstHop as PathReservationService.ReservationResult.Success
		val litAfterFirstHop = litSemaphoreNames()

		val sem1 = semaphoreNamed("sem1")
		val requiredNext = blockBetweenRefs("RailSemaphore:sem1", "RailSwitch:swA")
		requiredNext.setUpPath(sem1, "other-train")

		service.reservePathToAnyNextSemaphore("train1", sem1, requiredNext)

		assertThat(litSemaphoreNames() - litAfterFirstHop.toSet())
			.withMessage("the rolled-back candidate must not leave any new aspect standing")
			.isEmpty()
		assertThat(service.getReservedBlocks("train1").map { it.staticRef.toString() }.toSet())
			.withMessage("the rolled-back candidate must not disturb the train's live reservation")
			.isEqualTo(firstHop.reservedBlocks.map { it.staticRef.toString() }.toSet())
	}

	@Test
	@DisplayName("a rolled-back bypass candidate registers no switches and locks none")
	fun bypassRollbackLocksNoSwitchesWhenNothingSurvives() {
		val registry: PathReservationRegistry = simulationContext.scope.get()
		val sem1 = semaphoreNamed("sem1")
		val requiredNext = blockBetweenRefs("RailSemaphore:sem1", "RailSwitch:swB")
		requiredNext.setUpPath(sem1, "other-train")

		val result = service.reservePathToAnyNextSemaphore("train1", sem1, requiredNext)

		// The call must fail: every candidate either bypasses the required block (rolled back) or
		// is blocked, and the sem1 -> swA -> sem2 candidate is permanently geometrically impossible
		// (swA must join F-to-G, a main-to-branch join SIMPLE_RIGHT_FALSE cannot make). Which
		// failure class comes back is deliberately not pinned here — this test's concern is the
		// switch cleanup below, which runs identically regardless. (It is AllPathsBlocked since
		// Issue #937; PathReservationOrientedSeparatorOverloadTest owns that rule.)
		assertThat(result)
			.withMessage("a reservation whose every candidate failed must not report success")
			.isNotInstanceOf<PathReservationService.ReservationResult.Success>()
		// The transactional rollback extends the block/signal cleanup to switch state: a rejected
		// candidate may not leave switches locked or registered to the train — that locks track
		// the train never reserved, blocking other trains from routing through it.
		assertThat(registry.getSwitches("train1"))
			.withMessage("a rejected candidate must not leave switches registered to the train")
			.isEmpty()
		assertThat(switches().filter { it.locked }.map { it.name })
			.withMessage("the candidate's switch locks must be undone when its reservation is rolled back")
			.isEmpty()
	}

	@Test
	@DisplayName("the rollback restores the pre-attempt PathInfo and switch registrations exactly")
	fun bypassRollbackRestoresPathInfoAndSwitchesToTheirPreAttemptSnapshots() {
		val registry: PathReservationRegistry = simulationContext.scope.get()
		// Westbound (Issue #1064): a first hop must end at a signal facing the train. sem1 faces west,
		// so a train from B can be routed to it; a train from A could not (G8 refuses A -> sem1).
		// The bypass shape is the mirror image of the eastbound tests above: the block on sem1's far
		// side, towards swA, is taken, and the route must go round the loop through sem2 instead.
		val entry = inOutNamed("B")
		val firstHop = service.reservePath("train1", entry, semaphoreNamed("sem1"))
		assertThat(firstHop).isInstanceOf<PathReservationService.ReservationResult.Success>()
		val pathInfoBefore = requireNotNull(registry.getPathInfo("train1"))
		val switchesBefore = registry.getSwitches("train1").toSet()
		val lockedBefore = switches().associate { it.name to it.locked }

		val sem1 = semaphoreNamed("sem1")
		val requiredNext = blockBetweenRefs("RailSemaphore:sem1", "RailSwitch:swA")
		requiredNext.setUpPath(sem1, "other-train")
		service.reservePathToAnyNextSemaphore("train1", sem1, requiredNext)

		// A rejected candidate's PathInfo must not stay merged into the train's navigation metadata:
		// it points through a route that was just released, steering the train onto the rejected path.
		assertThat(registry.getPathInfo("train1"))
			.withMessage("the rolled-back candidate must not leave a PathInfo merged through the rejected route")
			.isSameInstanceAs(pathInfoBefore)
		assertThat(registry.getSwitches("train1").toSet())
			.withMessage("the rolled-back candidate must not leave switches registered beyond the live reservation's")
			.isEqualTo(switchesBefore)
		assertThat(switches().associate { it.name to it.locked })
			.withMessage("candidate switch locks must be undone; the live reservation's locks must survive")
			.isEqualTo(lockedBefore)
	}

	/**
	 * The pre-#1390 `ReservationTargetDiscovery.findNextSemaphoresVia`, kept as a test oracle: one travel
	 * direction taken at [start] for the whole walk, every edge followed at a switch, one visit per
	 * separator. This is what offered the bypass target.
	 */
	private fun preIssue1390Targets(
		start: DynamicPathSeparator,
		next: TrackSection
	): List<DynamicPathSeparator> {
		val grid = simulationContext.getRailWayNetGrid()
		val graph = simulationContext.getGraph()
		val travelDirection =
			graph
				.assignedEdges(grid.getLocation(start)!!)
				.entries
				.first { it.value == next }
				.key
		val found = mutableListOf<DynamicPathSeparator>()
		val queue = ArrayDeque(listOf<Pair<PathSeparator, TrackSection>>(start to next))
		val visited = mutableSetOf<PathSeparator>(start)
		while (queue.isNotEmpty()) {
			val (from, section) = queue.removeFirst()
			val reached = section.getSecondEnd(from)
			if (!visited.add(reached)) continue
			val stop =
				when {
					reached is InOut || reached is DynamicInOut -> true
					reached is OrientedPathSeparator -> reached.direction() == travelDirection
					else -> false
				}
			if (stop) {
				found += simulationContext.toDynamic(reached)
			} else {
				val location = grid.getLocation(reached) ?: continue
				graph
					.assignedEdges(location)
					.values
					.filter { it != section }
					.forEach { queue += reached to it }
			}
		}
		val distinct = found.distinct()
		return distinct.filterIsInstance<DynamicInOut>() + distinct.filterNot { it is DynamicInOut }
	}

	private fun semaphoreNamed(name: String): DynamicRailSemaphore =
		separators().filterIsInstance<DynamicRailSemaphore>().single { it.name == name }

	private fun litSemaphoreNames(): List<String> =
		separators()
			.filterIsInstance<DynamicRailSemaphore>()
			.filter { it.signal.isAllowing() }
			.mapNotNull { it.name }

	private fun separators(): List<DynamicPathSeparator> =
		simulationContext.cellsOfType<DynamicPathSeparator>().filter { it is DynamicRailSemaphore || it is DynamicInOut }

	private fun switches(): List<DynamicRailSwitch> = simulationContext.cellsOfType<DynamicRailSwitch>()

	/**
	 * The block whose `staticRef` names both [a] and [b] as its ends (a substring match on the static
	 * refs, unlike the base's by-name [blockBetween]).
	 */
	private fun blockBetweenRefs(
		a: String,
		b: String
	): DynamicTrackBlock {
		val grid = simulationContext.getRailWayNetGrid()
		val graph = simulationContext.getGraph()
		for (x in 0 until grid.cols) {
			for (y in 0 until grid.rows) {
				val cell = grid[Point(x, y)] ?: continue
				val location = grid.getLocation(cell) ?: continue

				@Suppress("UNCHECKED_CAST")
				val edges = runCatching { graph.assignedEdges(location) as Map<*, *> }.getOrNull() ?: continue
				edges.values.forEach { edge ->
					val block = (edge as? TrackSection)?.getTrackBlock() as? DynamicTrackBlock
					val ends = block?.staticRef?.toString()
					if (ends != null && ends.contains(a) && ends.contains(b)) return block
				}
			}
		}
		error("No block between $a and $b in parallel-routes.xml")
	}
}
