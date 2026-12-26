/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import assertk.assertions.prop
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.RailwayNetGrid
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.navigation.PathRelease
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.PreconditionChange
import cz.vutbr.fit.interlockSim.context.navigation.PreconditionChangeKind
import cz.vutbr.fit.interlockSim.context.navigation.RoutingServices
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.RailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.cells.createConstantInstance
import cz.vutbr.fit.interlockSim.objects.cells.createDynamicInstance
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.GeometricReason
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.sim.MultiTrainLoop
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.Train
import cz.vutbr.fit.interlockSim.testutil.coversEverySealedSubclassOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.assertFailsWith

/**
 * Unit tests for [DefaultNetworkActuatorPort].
 *
 * All simulation objects are mocked with MockK so tests run without a live kDisco
 * simulation.  The grid is set up as a 3×1 strip; test elements are placed at
 * specific positions.
 *
 * @since Issue #545 (SP0.6 — Goal 10)
 */
@DisplayName("DefaultNetworkActuatorPort — unit coverage")
class DefaultNetworkActuatorPortTest {
	// ── Helpers ────────────────────────────────────────────────────────────

	private fun inOut(name: String): DynamicInOut {
		val staticRef = mockk<InOut>(relaxed = true)
		every { staticRef.getName() } returns name
		return mockk<DynamicInOut>(relaxed = true).also {
			every { it.name } returns name
			every { it.staticRef } returns staticRef
		}
	}

	private fun semaphore(
		name: String,
		signal: Signal = Signal.STOP
	): DynamicRailSemaphore =
		mockk<DynamicRailSemaphore>(relaxed = true).also {
			every { it.name } returns name
			every { it.signal } returns signal
		}

	/**
	 * Real mutable [DynamicRailSemaphore] with a non-blank [name] so the port's
	 * `buildSemaphoreCache` picks it up.  The [signal] is set through the real setter so
	 * `setSignalAspect` post-condition checks reflect actual state.
	 */
	private fun realDynamicSemaphore(
		name: String,
		signal: Signal = Signal.STOP
	): DynamicRailSemaphore =
		createDynamicInstance(RailSemaphore(name, true, Cell.SpatialType.HORIZONTAL)).also {
			it.signal = signal
		}

	/**
	 * Real *constant* [DynamicRailSemaphore] (fixed aspect, writes ignored) — models
	 * predzvěst / narážník / rychlostnik.
	 */
	private fun realConstantSemaphore(
		name: String,
		signal: Signal
	): DynamicRailSemaphore = createConstantInstance(RailSemaphore(name, true, Cell.SpatialType.HORIZONTAL), signal)

	private fun switch(
		name: String,
		conf: RailSwitch.Conf = RailSwitch.Conf.MAIN,
		locked: Boolean = false
	): DynamicRailSwitch =
		mockk<DynamicRailSwitch>(relaxed = true).also {
			every { it.name } returns name
			every { it.conf } returns conf
			every { it.locked } returns locked
		}

	/**
	 * Builds a minimal [SimulationEnvironment] stub for [DefaultNetworkActuatorPort].
	 *
	 * [inOuts] populates `getInOuts()`; [cells] maps (col, row) → [Cell] for the 3×1 grid;
	 * [reservationService] is wired into the routing services.
	 */
	@Suppress("UNCHECKED_CAST")
	private fun env(
		inOuts: Collection<DynamicInOut> = emptyList(),
		cells: Map<Pair<Int, Int>, Cell?> = emptyMap(),
		reservationService: PathReservationService = mockk(relaxed = true)
	): Pair<SimulationEnvironment, PathReservationService> {
		val grid = mockk<RailwayNetGrid<Cell>>(relaxed = true)
		every { grid.cols } returns 3
		every { grid.rows } returns 1
		for (c in 0 until 3) {
			every { grid.getCellAt(c, 0) } returns cells[c to 0]
		}

		val routingServices = mockk<RoutingServices>(relaxed = true)
		every { routingServices.getPathReservationService() } returns reservationService

		val e = mockk<SimulationEnvironment>(relaxed = true)
		every { e.getInOuts() } returns inOuts
		every { e.getRailWayNetGrid() } returns grid
		every { e.getRoutingServices() } returns routingServices
		return e to reservationService
	}

	private fun port(
		inOuts: Collection<DynamicInOut> = emptyList(),
		cells: Map<Pair<Int, Int>, Cell?> = emptyMap(),
		reservationService: PathReservationService = mockk(relaxed = true)
	): DefaultNetworkActuatorPort {
		val (e, svc) = env(inOuts, cells, reservationService)
		return DefaultNetworkActuatorPort(e, svc)
	}

	// ── requestRoute ────────────────────────────────────────────────────────

	@Nested
	@DisplayName("requestRoute()")
	inner class RequestRoute {
		@Test
		@DisplayName("blank trainName throws IllegalArgumentException")
		fun blankTrainNameThrows() {
			val a = inOut("A")
			val b = inOut("B")
			val p = port(inOuts = listOf(a, b))
			assertFailsWith<IllegalArgumentException> {
				p.requestRoute("", "A", "B")
			}
		}

		@Test
		@DisplayName("unknown fromEndpointName returns UnresolvedEndpoint naming it")
		fun unknownFromIsUnresolvedEndpoint() {
			val b = inOut("B")
			val p = port(inOuts = listOf(b))
			assertThat(p.requestRoute("T1", "NOPE", "B"))
				.isEqualTo(RouteRequestResult.UnresolvedEndpoint("NOPE"))
		}

		@Test
		@DisplayName("unknown toEndpointName returns UnresolvedEndpoint naming it")
		fun unknownToIsUnresolvedEndpoint() {
			val a = inOut("A")
			val p = port(inOuts = listOf(a))
			assertThat(p.requestRoute("T1", "A", "NOPE"))
				.isEqualTo(RouteRequestResult.UnresolvedEndpoint("NOPE"))
		}

		@Test
		@DisplayName("Success result maps to RouteRequestResult.Reserved")
		fun successMapsToReserved() {
			val a = inOut("A")
			val b = inOut("B")
			val blocks = listOf(mockk<DynamicTrackBlock>(relaxed = true))
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.reservePath("T1", a, b) } returns
				PathReservationService.ReservationResult.Success(blocks)

			val p = port(inOuts = listOf(a, b), reservationService = svc)
			val result = p.requestRoute("T1", "A", "B")

			assertThat(result)
				.isInstanceOf<RouteRequestResult.Reserved>()
				.prop(RouteRequestResult.Reserved::trainName)
				.isEqualTo("T1")
		}

		@Test
		@DisplayName("Reserved result carries correct blocksCount")
		fun reservedHasBlocksCount() {
			val a = inOut("A")
			val b = inOut("B")
			val twoBlocks =
				listOf(
					mockk<DynamicTrackBlock>(relaxed = true),
					mockk<DynamicTrackBlock>(relaxed = true)
				)
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.reservePath("T1", a, b) } returns
				PathReservationService.ReservationResult.Success(twoBlocks)

			val p = port(inOuts = listOf(a, b), reservationService = svc)
			val result = p.requestRoute("T1", "A", "B") as RouteRequestResult.Reserved

			assertThat(result.blocksCount).isEqualTo(2)
		}

		@Test
		@DisplayName("NoPathExists result maps to RouteRequestResult.NoRouteExists")
		fun noPathMapsToNoRoute() {
			val a = inOut("A")
			val b = inOut("B")
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.reservePath("T1", a, b) } returns
				PathReservationService.ReservationResult.NoPathExists()

			val p = port(inOuts = listOf(a, b), reservationService = svc)
			val result = p.requestRoute("T1", "A", "B")

			assertThat(result).isInstanceOf<RouteRequestResult.NoRouteExists>()
		}

		@Test
		@DisplayName("AllPathsBlocked result maps to RouteRequestResult.AllPathsBlocked")
		fun allBlockedMapsToAllBlocked() {
			val a = inOut("A")
			val b = inOut("B")
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.reservePath("T1", a, b) } returns
				PathReservationService.ReservationResult.AllPathsBlocked(3)

			val p = port(inOuts = listOf(a, b), reservationService = svc)
			val result = p.requestRoute("T1", "A", "B")

			assertThat(result).isInstanceOf<RouteRequestResult.AllPathsBlocked>()
		}

		@Test
		@DisplayName("Conflict result maps to RouteRequestResult.Conflict carrying block and owner")
		fun conflictMapsToConflict() {
			val a = inOut("A")
			val b = inOut("B")
			val conflictBlock = mockk<DynamicTrackBlock>(relaxed = true)
			every { conflictBlock.name } returns "blockX"
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.reservePath("T1", a, b) } returns
				PathReservationService.ReservationResult.Conflict(conflictBlock, "T2")

			val p = port(inOuts = listOf(a, b), reservationService = svc)
			val result = p.requestRoute("T1", "A", "B") as RouteRequestResult.Conflict

			assertThat(result.blockName).isEqualTo("blockX")
			assertThat(result.existingOwner).isEqualTo("T2")
		}

		@Test
		@DisplayName("Conflict result with unnamed block maps blockName to null")
		fun conflictMapsUnnamedBlockToNull() {
			val a = inOut("A")
			val b = inOut("B")
			val conflictBlock = mockk<DynamicTrackBlock>(relaxed = true)
			every { conflictBlock.name } returns null
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.reservePath("T1", a, b) } returns
				PathReservationService.ReservationResult.Conflict(conflictBlock, "T3")

			val p = port(inOuts = listOf(a, b), reservationService = svc)
			val result = p.requestRoute("T1", "A", "B") as RouteRequestResult.Conflict

			assertThat(result.blockName).isNull()
			assertThat(result.existingOwner).isEqualTo("T3")
		}

		@Test
		@DisplayName("partial route InOut → Semaphore is accepted")
		fun partialRouteInOutToSemaphore() {
			val a = inOut("A")
			val s1 = semaphore("S1")
			val blocks = listOf(mockk<DynamicTrackBlock>(relaxed = true))
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.reservePath("T1", a, s1) } returns
				PathReservationService.ReservationResult.Success(blocks)

			val p = port(inOuts = listOf(a), cells = mapOf((1 to 0) to s1), reservationService = svc)
			val result = p.requestRoute("T1", "A", "S1")

			assertThat(result).isInstanceOf<RouteRequestResult.Reserved>()
		}

		@Test
		@DisplayName("partial route Semaphore → InOut is accepted")
		fun partialRouteSemaphoreToInOut() {
			val s1 = semaphore("S1")
			val b = inOut("B")
			val blocks = listOf(mockk<DynamicTrackBlock>(relaxed = true))
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.reservePath("T1", s1, b) } returns
				PathReservationService.ReservationResult.Success(blocks)

			val p = port(inOuts = listOf(b), cells = mapOf((0 to 0) to s1), reservationService = svc)
			val result = p.requestRoute("T1", "S1", "B")

			assertThat(result).isInstanceOf<RouteRequestResult.Reserved>()
		}

		@Test
		@DisplayName("unknown endpoint (neither InOut nor Semaphore) returns UnresolvedEndpoint")
		fun unknownEndpointIsUnresolvedEndpoint() {
			val a = inOut("A")
			val s1 = semaphore("S1")
			val p = port(inOuts = listOf(a), cells = mapOf((0 to 0) to s1))
			assertThat(p.requestRoute("T1", "A", "UNKNOWN"))
				.isEqualTo(RouteRequestResult.UnresolvedEndpoint("UNKNOWN"))
		}
	}

	// ── requestRoute maps the kernel result (converted from the facade-branch tests, Issue #1459) ──

	/**
	 * Issue #1459 (SP3.4): the port has one body, `reserveByEndpoints`, which resolves both names with
	 * the port's own index and maps the [PathReservationService.ReservationResult] through
	 * `toRouteResponse` → `classifyDenial`. The tests that drove the former facade branch with a mocked
	 * facade (deleted by Issue #1460) now stub [PathReservationService.reservePath]
	 * and assert the same [RouteRequestResult]; the former "facade branch ≡ legacy branch" property
	 * became this one table, because only one branch is left.
	 */
	@Nested
	@DisplayName("requestRoute() maps each kernel result (Issue #1459)")
	inner class RequestRouteMapsTheKernelResult {
		private fun requestThroughStub(reservation: PathReservationService.ReservationResult): RouteRequestResult {
			val a = inOut("A")
			val b = inOut("B")
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.reservePath("T1", a, b) } returns reservation
			return port(inOuts = listOf(a, b), reservationService = svc).requestRoute("T1", "A", "B")
		}

		@ParameterizedTest(name = "{0}")
		@MethodSource("cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPortTest#reservationResultSamples")
		@DisplayName("each ReservationResult maps to its RouteRequestResult")
		fun mapsEachReservationResult(
			@Suppress("UNUSED_PARAMETER") subtype: String,
			sample: () -> Pair<PathReservationService.ReservationResult, RouteRequestResult>
		) {
			// The sample is built here, not in the provider: a mock stubbed while JUnit builds the
			// arguments did not keep its stub for the conflicting block's name.
			val (reservation, expected) = sample()
			assertThat(requestThroughStub(reservation)).isEqualTo(expected)
		}

		@Test
		@DisplayName("the sample table covers every ReservationResult subtype")
		fun samplesCoverEveryReservationResultSubtype() {
			@Suppress("UNCHECKED_CAST")
			val samples =
				reservationResultSamples().map {
					val sample = checkNotNull(it.get()[1])
					(sample as () -> Pair<PathReservationService.ReservationResult, RouteRequestResult>)().first
				}
			assertThat(samples)
				.coversEverySealedSubclassOf(PathReservationService.ReservationResult::class)
		}

		/**
		 * Test F-a (Issue #834, task alpha-7a): a kernel `NoPathExists` reaches the caller as
		 * [RouteRequestResult.NoRouteExists] naming both requested endpoints.
		 */
		@Test
		@DisplayName("NoPathExists maps to NoRouteExists naming both endpoints")
		fun noPathNamesBothEndpoints() {
			assertThat(requestThroughStub(PathReservationService.ReservationResult.NoPathExists()))
				.isEqualTo(RouteRequestResult.NoRouteExists("A", "B"))
		}

		/** Test F-c (Issue #834, task alpha-7a): the real candidate-path count survives, never collapsed to 0. */
		@Test
		@DisplayName("AllPathsBlocked(n) preserves n (never collapses to 0)")
		fun allPathsBlockedPreservesAttemptedPaths() {
			val result = requestThroughStub(PathReservationService.ReservationResult.AllPathsBlocked(3))

			assertThat(result).isEqualTo(
				RouteRequestResult.AllPathsBlocked(
					3,
					Denial.Contention(DenialCode.ALL_PATHS_BLOCKED, "All paths blocked (A → B, attempts: 3)")
				)
			)
		}

		/**
		 * Task A-R1b (Issue #893): a non-contiguous origin surfaces as
		 * [RouteRequestResult.OriginNotContiguous] with the kernel's reason verbatim.
		 */
		@Test
		@DisplayName("NonContiguousStart maps to OriginNotContiguous, reason preserved")
		fun nonContiguousStartPreservesTheReason() {
			val reason = "T1 holds no block bounded by 'A'; legal origins: X, Y"

			val result =
				requestThroughStub(PathReservationService.ReservationResult.NonContiguousStart(startName = "A", reason = reason))

			assertThat(result).isEqualTo(RouteRequestResult.OriginNotContiguous("A", reason))
		}

		/**
		 * Test F-f (Issue #834) and Issue #973: an unknown endpoint is refused before the kernel runs. It
		 * carries the endpoint's name and is never a contention result, and no reservation is attempted.
		 */
		@Test
		@DisplayName("an unknown endpoint is UnresolvedEndpoint and never reaches reservePath")
		fun unknownEndpointNeverReachesTheKernel() {
			val svc = mockk<PathReservationService>(relaxed = true)
			val p = port(inOuts = listOf(inOut("A")), reservationService = svc)

			assertThat(p.requestRoute("T1", "A", "UNKNOWN")).isEqualTo(RouteRequestResult.UnresolvedEndpoint("UNKNOWN"))
			verify(exactly = 0) { svc.reservePath(any(), any(), any()) }
			verify(exactly = 0) { svc.reservePath(any(), any(), any(), any()) }
		}

		@Test
		@DisplayName("a blank trainName fails fast before the kernel is asked")
		fun blankTrainNameNeverReachesTheKernel() {
			val svc = mockk<PathReservationService>(relaxed = true)
			val p = port(inOuts = listOf(inOut("A"), inOut("B")), reservationService = svc)

			assertThat(
				runCatching { p.requestRoute("", "A", "B") }.exceptionOrNull()
			).isNotNull().isInstanceOf(IllegalArgumentException::class.java)

			verify(exactly = 0) { svc.reservePath(any(), any(), any()) }
		}
	}

	// ── requestRoute checks the train id (ADR part 1b O2, owner ruling O6, Issue #1459) ──

	/**
	 * Issue #1459 (ADR part 1b open point O2, owner ruling O6): `requestRoute` reserves only for a
	 * train the main process knows, approved or queued, so no route can get a phantom owner. An unknown
	 * id is a [RouteRequestResult.UnknownTrain] result, never an exception: the synchronous
	 * `applyDecision` catches [IllegalArgumentException] and drops the decision without a trace. With
	 * no main process, or one with no train list, the check is skipped, as
	 * `RequestRouteTool.knownTrainIds` does.
	 */
	@Nested
	@DisplayName("requestRoute() checks the train id (Issue #1459)")
	inner class RequestRouteTrainCheck {
		private val a = inOut("A")
		private val b = inOut("B")
		private val blocks = listOf(mockk<DynamicTrackBlock>(relaxed = true))

		private fun train(name: String): Train = mockk<Train>(relaxed = true).also { every { it.name } returns name }

		private fun shuntingLoop(
			approved: List<String> = emptyList(),
			queued: List<String> = emptyList()
		): ShuntingLoop =
			mockk<ShuntingLoop>(relaxed = true).also { loop ->
				every { loop.getApprovedTrains() } returns approved.map(::train)
				every { loop.latestDispatchLoopSnapshot() } returns
					DispatchLoopSnapshot(
						queuedTrains = queued.map { QueuedTrainObservation(it, "B", "A") },
						innerBlockInputs = emptyList(),
						outerBlockInputs = emptyList()
					)
			}

		private fun portUnder(
			mainProcess: LoopProcess?,
			svc: PathReservationService
		): DefaultNetworkActuatorPort {
			val (e, _) = env(inOuts = listOf(a, b), reservationService = svc)
			val context = mockk<DefaultSimulationContext>(relaxed = true)
			every { context.getInOuts() } returns e.getInOuts()
			every { context.getRailWayNetGrid() } returns e.getRailWayNetGrid()
			every { context.getRoutingServices() } returns e.getRoutingServices()
			every { context.mainProcess } returns mainProcess
			return DefaultNetworkActuatorPort(context, svc)
		}

		private fun grantingService(trainName: String): PathReservationService =
			mockk<PathReservationService>(relaxed = true).also { svc ->
				every { svc.reservePath(trainName, a, b) } returns PathReservationService.ReservationResult.Success(blocks)
			}

		@Test
		@DisplayName("an approved train gets its route")
		fun approvedTrainIsReserved() {
			val p = portUnder(shuntingLoop(approved = listOf("T1")), grantingService("T1"))

			assertThat(p.requestRoute("T1", "A", "B")).isEqualTo(RouteRequestResult.Reserved("T1", 1))
		}

		@Test
		@DisplayName("a queued train gets its route")
		fun queuedTrainIsReserved() {
			val p = portUnder(shuntingLoop(queued = listOf("T2")), grantingService("T2"))

			assertThat(p.requestRoute("T2", "A", "B")).isEqualTo(RouteRequestResult.Reserved("T2", 1))
		}

		@Test
		@DisplayName("an unknown train is UnknownTrain and the kernel is never asked")
		fun unknownTrainIsRefusedBeforeTheKernel() {
			val svc = grantingService("T9")
			val p = portUnder(shuntingLoop(approved = listOf("T1"), queued = listOf("T2")), svc)

			assertThat(p.requestRoute("T9", "A", "B")).isEqualTo(RouteRequestResult.UnknownTrain("T9"))
			verify(exactly = 0) { svc.reservePath(any(), any(), any()) }
		}

		@Test
		@DisplayName("an approved-only main process (MultiTrainLoop) checks its approved trains")
		fun approvedOnlyMainProcessChecksApprovedTrains() {
			val loop =
				mockk<MultiTrainLoop>(relaxed = true).also {
					every { it.getApprovedTrains() } returns listOf(train("T1"))
				}
			val p = portUnder(loop, grantingService("T1"))

			assertThat(p.requestRoute("T1", "A", "B")).isEqualTo(RouteRequestResult.Reserved("T1", 1))
			assertThat(p.requestRoute("T9", "A", "B")).isEqualTo(RouteRequestResult.UnknownTrain("T9"))
		}

		@Test
		@DisplayName("with no main process the check is skipped")
		fun noMainProcessSkipsTheCheck() {
			val p = portUnder(null, grantingService("T9"))

			assertThat(p.requestRoute("T9", "A", "B")).isEqualTo(RouteRequestResult.Reserved("T9", 1))
		}

		@Test
		@DisplayName("a main process without a train list skips the check")
		fun mainProcessWithoutATrainListSkipsTheCheck() {
			val p = portUnder(mockk<LoopProcess>(relaxed = true), grantingService("T9"))

			assertThat(p.requestRoute("T9", "A", "B")).isEqualTo(RouteRequestResult.Reserved("T9", 1))
		}

		@Test
		@DisplayName("a blank trainName still throws, before the train check")
		fun blankTrainNameStillThrows() {
			val p = portUnder(shuntingLoop(approved = listOf("T1")), grantingService("T1"))

			assertFailsWith<IllegalArgumentException> { p.requestRoute(" ", "A", "B") }
		}
	}

	// ── releaseRoute ────────────────────────────────────────────────────────

	@Nested
	@DisplayName("releaseRoute()")
	inner class ReleaseRoute {
		@Test
		@DisplayName("blank trainName throws IllegalArgumentException")
		fun blankTrainNameThrows() {
			val p = port()
			assertFailsWith<IllegalArgumentException> { p.releaseRoute("") }
		}

		@Test
		@DisplayName("returns true when PathReservationService released at least one block")
		fun trueWhenBlocksReleased() {
			val released = listOf(mockk<DynamicTrackBlock>(relaxed = true))
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.releasePathDetailed("T1") } returns PathRelease(released, emptyList())

			val p = port(reservationService = svc)

			assertThat(p.releaseRoute("T1")).isTrue()
		}

		@Test
		@DisplayName("returns false when no blocks were released and no signal was cleared")
		fun falseWhenNothingReleased() {
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.releasePathDetailed("T99") } returns PathRelease(emptyList(), emptyList())
			every { svc.hasClearedSignals("T99") } returns false

			val p = port(reservationService = svc)

			assertThat(p.releaseRoute("T99")).isFalse()
		}

		/**
		 * Issue #893 task A7 (G7): `DefaultPathReservationService.releasePath` resets a train's
		 * cleared signals even when it has zero blocks left to give back (reachable after a
		 * partial release reclaimed the train's un-travelled tail, tasks A3/A4). Before this fix,
		 * `releaseRoute` reported `false` here despite the signal genuinely being reset --
		 * `OrphanReservationSweeper` never counted the reclaim and retried the same owner every
		 * sweep. Per the binding traffic-simulation-expert R5 ruling, `releaseRoute` means "the
		 * train's route state is now clear": `true` whenever blocks OR signals were released.
		 */
		@Test
		@DisplayName("returns true when only a signal was cleared, even with zero blocks released")
		fun trueWhenOnlySignalCleared() {
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.releasePathDetailed("T50") } returns PathRelease(emptyList(), emptyList())
			every { svc.hasClearedSignals("T50") } returns true

			val p = port(reservationService = svc)

			assertThat(p.releaseRoute("T50")).isTrue()
		}

		/**
		 * `hasClearedSignals` is read BEFORE `releasePath` is called, since `releasePath` purges
		 * that very bookkeeping as part of resetting the signal (see
		 * `PathReservationService.hasClearedSignals` KDoc). A stub that only returns `true` when
		 * queried while the train's registered blocks are still intact catches an implementation
		 * that accidentally reordered the two calls.
		 */
		@Test
		@DisplayName("hasClearedSignals is queried before releasePath purges its bookkeeping")
		fun hasClearedSignalsQueriedBeforeReleasePath() {
			var released = false
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.hasClearedSignals("T51") } answers { !released }
			every { svc.releasePathDetailed("T51") } answers {
				released = true
				PathRelease(emptyList(), emptyList())
			}

			val p = port(reservationService = svc)

			assertThat(p.releaseRoute("T51")).isTrue()
		}

		/**
		 * Deliberate scope boundary of task A7 (G7): a train that holds neither a block nor a
		 * cleared signal still reports `false`. This is NOT a "genuine failure" masked as one --
		 * it is the case `DispatchDecisionApplier` surfaces to the LLM dispatcher as a distinct
		 * `NO_RESERVATION` outcome (see `AppliedOutcomeChannelSp2c17Test.releaseRouteNoReservationRendered`
		 * in `:dispatcher-agent`), which collapsing into the same `true` as a genuine release would
		 * erase for no gain: `OrphanReservationSweeper` never calls `releaseRoute` for a train with
		 * zero footprint in the first place (it only visits owners the snapshot already shows
		 * holding a block), so widening `true` to this case fixes no reachable defect and would
		 * only remove a working diagnostic signal.
		 */
		@Test
		@DisplayName("stays false (not forced idempotent-true) when neither blocks nor a signal existed")
		fun falseWhenNeitherBlocksNorSignalExisted() {
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.releasePathDetailed("T52") } returns PathRelease(emptyList(), emptyList())
			every { svc.hasClearedSignals("T52") } returns false

			val p = port(reservationService = svc)

			assertThat(p.releaseRoute("T52")).isFalse()
		}

		@Test
		@DisplayName("releaseRouteDetailed reports deferred blocks under their stable ids (Issue #1050)")
		fun releaseRouteDetailedReportsDeferredBlocks() {
			val kept = mockk<DynamicTrackBlock>(relaxed = true)
			every { kept.name } returns "k1"
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.releasePathDetailed("T1") } returns PathRelease(emptyList(), listOf(kept))
			every { svc.hasClearedSignals("T1") } returns false

			val p = port(reservationService = svc)

			val release = p.releaseRouteDetailed("T1")
			assertThat(release.anyReleased, "a deferred release still changed the route state").isTrue()
			assertThat(release.deferredBlockIds, "the kept block's stable id").isEqualTo(listOf("k1"))
			assertThat(release.deferred).isTrue()
		}

		@Test
		@DisplayName("a refused release reports anyReleased as before but no state change (Issue #1476)")
		fun refusedReleaseReportsNoStateChange() {
			val kept = mockk<DynamicTrackBlock>(relaxed = true)
			every { kept.name } returns "k1"
			val svc = mockk<PathReservationService>(relaxed = true)
			// The #1242 refusal: the whole route deferred, no block freed, no signal reset -- while the
			// train still holds cleared signals.
			every { svc.releasePathDetailed("T1") } returns PathRelease(emptyList(), listOf(kept), signalsReset = 0)
			every { svc.hasClearedSignals("T1") } returns true

			val release = port(reservationService = svc).releaseRouteDetailed("T1")

			assertThat(release.anyReleased, "the legacy flag keeps its meaning").isTrue()
			assertThat(release.changedState, "nothing changed").isFalse()
		}

		@Test
		@DisplayName("a deferral that set signals to STOP reports a state change (Issue #1476)")
		fun deferralThatResetSignalsReportsAStateChange() {
			val kept = mockk<DynamicTrackBlock>(relaxed = true)
			every { kept.name } returns "k1"
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.releasePathDetailed("T1") } returns PathRelease(emptyList(), listOf(kept), signalsReset = 2)
			every { svc.hasClearedSignals("T1") } returns true

			assertThat(port(reservationService = svc).releaseRouteDetailed("T1").changedState).isTrue()
		}

		@Test
		@DisplayName("releaseRouteDetailed reports a fully freed route with nothing deferred (Issue #1050)")
		fun releaseRouteDetailedReportsAFullRelease() {
			val released = listOf(mockk<DynamicTrackBlock>(relaxed = true))
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.releasePathDetailed("T1") } returns PathRelease(released, emptyList())
			every { svc.hasClearedSignals("T1") } returns false

			val p = port(reservationService = svc)

			assertThat(p.releaseRouteDetailed("T1")).isEqualTo(RouteRelease(anyReleased = true, deferredBlockIds = emptyList()))
		}
	}

	@Nested
	@DisplayName("releaseRouteDetailed() interface default")
	inner class ReleaseRouteDetailedDefault {
		/** A port that overrides only the abstract contract methods, so the interface default runs. */
		private fun portWithoutDetailedOverride(released: Boolean): NetworkActuatorPort =
			object : NetworkActuatorPort {
				override fun requestRoute(
					trainName: String,
					fromEndpointName: String,
					toEndpointName: String,
					recheck: RouteRecheck?
				): RouteRequestResult = throw UnsupportedOperationException("requestRoute is not exercised by this test")

				override fun releaseRoute(trainName: String): Boolean = released

				override fun setSwitchPosition(
					switchName: String,
					position: RailSwitch.Conf
				): Boolean = false

				override fun setSignalAspect(
					semaphoreName: String,
					signal: Signal,
					trainName: String?
				): Boolean = false
			}

		@Test
		@DisplayName("the default delegates to releaseRoute and reports nothing deferred (Issue #1050)")
		fun defaultDelegatesToReleaseRouteAndReportsNothingDeferred() {
			assertThat(portWithoutDetailedOverride(released = true).releaseRouteDetailed("T1"))
				.isEqualTo(RouteRelease(anyReleased = true, deferredBlockIds = emptyList()))
			assertThat(portWithoutDetailedOverride(released = false).releaseRouteDetailed("T1").anyReleased).isFalse()
			assertThat(portWithoutDetailedOverride(released = true).releaseRouteDetailed("T1").deferred).isFalse()
		}
	}

	// ── setSwitchPosition ───────────────────────────────────────────────────

	@Nested
	@DisplayName("setSwitchPosition()")
	inner class SwitchPositionWrites {
		@Test
		@DisplayName("returns false for unknown switch name")
		fun unknownSwitchReturnsFalse() {
			val p = port(cells = emptyMap())
			assertThat(p.setSwitchPosition("NO_SUCH_SW", RailSwitch.Conf.MAIN)).isFalse()
		}

		@Test
		@DisplayName("returns false when switch is locked")
		fun lockedSwitchReturnsFalse() {
			val sw = switch("vA", locked = true)
			val p = port(cells = mapOf((0 to 0) to sw))
			assertThat(p.setSwitchPosition("vA", RailSwitch.Conf.BRANCH)).isFalse()
		}

		@Test
		@DisplayName("returns true when switch is already in requested position (no-op)")
		fun alreadyInPositionReturnsTrue() {
			val sw = switch("vA", conf = RailSwitch.Conf.MAIN, locked = false)
			val p = port(cells = mapOf((0 to 0) to sw))
			assertThat(p.setSwitchPosition("vA", RailSwitch.Conf.MAIN)).isTrue()
		}

		@Test
		@DisplayName("returns true when switch is locked but already in requested position (idempotent no-op)")
		fun lockedButAlreadyInPositionReturnsTrue() {
			val sw = switch("vA", conf = RailSwitch.Conf.MAIN, locked = true)
			val p = port(cells = mapOf((0 to 0) to sw))
			assertThat(p.setSwitchPosition("vA", RailSwitch.Conf.MAIN)).isTrue()
		}
	}

	// ── setSignalAspect ─────────────────────────────────────────────────────

	@Nested
	@DisplayName("setSignalAspect()")
	inner class SignalAspectWrites {
		@Test
		@DisplayName("returns false for unknown semaphore name")
		fun unknownSemaphoreReturnsFalse() {
			val p = port(cells = emptyMap())
			assertThat(p.setSignalAspect("NO_SEM", Signal.FREE)).isFalse()
		}

		@Test
		@DisplayName("upgrade STOP → FREE on dynamic semaphore returns true and sets the signal")
		fun upgradeOnDynamicSemaphoreReturnsTrue() {
			val sem = realDynamicSemaphore("zA", Signal.STOP)
			val p = port(cells = mapOf((0 to 0) to sem))

			val result = p.setSignalAspect("zA", Signal.FREE)

			assertThat(result).isTrue()
			assertThat(sem.signal).isEqualTo(Signal.FREE)
		}

		@Test
		@DisplayName("downgrade FREE → S30 on dynamic semaphore returns true and sets the signal")
		fun downgradeOnDynamicSemaphoreReturnsTrue() {
			val sem = realDynamicSemaphore("zA", Signal.FREE)
			val p = port(cells = mapOf((0 to 0) to sem))

			val result = p.setSignalAspect("zA", Signal.S30)

			assertThat(result).isTrue()
			assertThat(sem.signal).isEqualTo(Signal.S30)
		}

		@Test
		@DisplayName("setting the current aspect is a no-op that returns true")
		fun sameAspectReturnsTrue() {
			val sem = realDynamicSemaphore("zA", Signal.S60)
			val p = port(cells = mapOf((0 to 0) to sem))

			assertThat(p.setSignalAspect("zA", Signal.S60)).isTrue()
			assertThat(sem.signal).isEqualTo(Signal.S60)
		}

		@Test
		@DisplayName("constant semaphore refuses a change to a different aspect (returns false)")
		fun constantSemaphoreRefusesChange() {
			val sem = realConstantSemaphore("zA", Signal.FREE)
			val p = port(cells = mapOf((0 to 0) to sem))

			assertThat(p.setSignalAspect("zA", Signal.STOP)).isFalse()
			// Constant semaphore keeps its fixed aspect.
			assertThat(sem.signal).isEqualTo(Signal.FREE)
		}

		@Test
		@DisplayName("constant semaphore returns true when requested its own fixed aspect")
		fun constantSemaphoreSameAspectReturnsTrue() {
			val sem = realConstantSemaphore("zA", Signal.S40)
			val p = port(cells = mapOf((0 to 0) to sem))

			assertThat(p.setSignalAspect("zA", Signal.S40)).isTrue()
			assertThat(sem.signal).isEqualTo(Signal.S40)
		}

		/**
		 * G5 attribution slice (Issue #893, task A6): the plain 2-arg [DefaultNetworkActuatorPort.setSignalAspect]
		 * stays untracked (no trainId to attribute the write to) -- only the attributed 3-arg
		 * overload records the write with [PathReservationService.recordExternalClearedSemaphore],
		 * closing the tracking-contract hole a naive write would otherwise leave for any future
		 * caller. [svc] mirrors just enough of `DefaultPathReservationService`'s cleared-signal
		 * ledger to prove the round trip end-to-end: the attributed write must be reset by a
		 * later [DefaultNetworkActuatorPort.releaseRoute] for the same train.
		 */
		@Test
		@DisplayName("attributed overload records the write so releaseRoute(trainName) resets it")
		fun attributedWriteIsResetByReleaseRoute() {
			val sem = realDynamicSemaphore("zA", Signal.STOP)
			val cleared = mutableMapOf<String, MutableSet<DynamicRailSemaphore>>()
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.recordExternalClearedSemaphore(any(), any()) } answers {
				val trainId = firstArg<String>()
				val s = secondArg<DynamicRailSemaphore>()
				if (s.signal.isAllowing()) cleared.getOrPut(trainId) { mutableSetOf() }.add(s)
			}
			every { svc.hasClearedSignals(any()) } answers { cleared[firstArg<String>()]?.isNotEmpty() == true }
			every { svc.releasePathDetailed(any()) } answers {
				cleared.remove(firstArg<String>())?.forEach { it.signal = Signal.STOP }
				PathRelease(emptyList(), emptyList())
			}
			val p = port(cells = mapOf((0 to 0) to sem), reservationService = svc)

			val writeResult = p.setSignalAspect("zA", Signal.FREE, trainName = "T1")

			assertThat(writeResult).isTrue()
			assertThat(sem.signal).isEqualTo(Signal.FREE)

			val releaseResult = p.releaseRoute("T1")

			assertThat(releaseResult).isTrue()
			assertThat(sem.signal).isEqualTo(Signal.STOP)
		}

		@Test
		@DisplayName("plain (unattributed) write is not reset by a later releaseRoute for any train")
		fun unattributedWriteIsNotTrackedByReleaseRoute() {
			val sem = realDynamicSemaphore("zA", Signal.STOP)
			val svc = mockk<PathReservationService>(relaxed = true)
			every { svc.hasClearedSignals(any()) } returns false
			every { svc.releasePath(any()) } returns emptyList()
			val p = port(cells = mapOf((0 to 0) to sem), reservationService = svc)

			assertThat(p.setSignalAspect("zA", Signal.FREE)).isTrue()
			assertThat(sem.signal).isEqualTo(Signal.FREE)

			// No trainId was ever attributed, so no release call can know to reset it.
			p.releaseRoute("T1")

			assertThat(sem.signal).isEqualTo(Signal.FREE)
		}
	}

	companion object {
		/**
		 * One instance of every [PathReservationService.ReservationResult] subtype with the
		 * [RouteRequestResult] the port must return for a request `T1: A → B` (Issue #1459; it replaces
		 * the former `denialCauseSamples` and `reservationResults` tables of the two-branch port).
		 * Exhaustiveness is asserted, not assumed — see
		 * [RequestRouteMapsTheKernelResult.samplesCoverEveryReservationResultSubtype].
		 */
		@JvmStatic
		fun reservationResultSamples(): List<Arguments> {
			val geometric = "START semaphore for candidate 0 faces away from the requested direction of travel"
			val divergent = "non-contiguous merge: new path starts at zA but the stored path ends at doB2"
			val nonContiguous = "T1 holds no block bounded by 'A'; legal origins: B"

			fun sample(
				subtype: String,
				build: () -> Pair<PathReservationService.ReservationResult, RouteRequestResult>
			): Arguments = Arguments.of(subtype, build)
			return listOf(
				sample("Success") {
					PathReservationService.ReservationResult.Success(
						listOf(mockk<DynamicTrackBlock>(relaxed = true), mockk<DynamicTrackBlock>(relaxed = true))
					) to RouteRequestResult.Reserved("T1", 2)
				},
				sample("NoPathExists") {
					PathReservationService.ReservationResult.NoPathExists() to
						RouteRequestResult.NoRouteExists(
							"A",
							"B",
							Denial.Plain(DenialCode.NO_ROUTE_EXISTS, "No path exists: A → B")
						)
				},
				sample("RouteSearchInconclusive") {
					PathReservationService.ReservationResult.RouteSearchInconclusive(5, 6, listOf("S3")) to
						RouteRequestResult.RouteSearchInconclusive(
							"A",
							"B",
							Denial.Plain(
								DenialCode.ROUTE_SEARCH_INCONCLUSIVE,
								"Route search A → B stopped after 6 expanded nodes (budget 5); no answer about the pair",
								alternatives = listOf("S3")
							)
						)
				},
				sample("AllPathsBlocked") {
					PathReservationService.ReservationResult.AllPathsBlocked(attemptedPaths = 4) to
						RouteRequestResult.AllPathsBlocked(
							4,
							Denial.Contention(DenialCode.ALL_PATHS_BLOCKED, "All paths blocked (A → B, attempts: 4)")
						)
				},
				sample("Conflict") {
					val block = mockk<DynamicTrackBlock>(relaxed = true)
					every { block.name } returns "U7"
					PathReservationService.ReservationResult.Conflict(block, "T2") to
						RouteRequestResult.Conflict(
							"U7",
							"T2",
							Denial.Contention(
								DenialCode.CONFLICT,
								"Block U7 occupied by train T2",
								blockedBy = listOf("T2"),
								conflictAt = ConflictElement(ConflictKind.BLOCK, "U7", holder = "T2")
							)
						)
				},
				sample("NonContiguousStart") {
					PathReservationService.ReservationResult.NonContiguousStart("A", nonContiguous, listOf("B")) to
						RouteRequestResult.OriginNotContiguous(
							"A",
							nonContiguous,
							Denial.Plain(DenialCode.ORIGIN_NOT_CONTIGUOUS, nonContiguous, alternatives = listOf("B"))
						)
				},
				sample("GeometricallyImpossible") {
					PathReservationService.ReservationResult.GeometricallyImpossible(
						reason = geometric,
						failure =
							PathReservationService.GeometricFailure(GeometricReason.REAR_FACING_START, 0, null, emptyList(), geometric)
					) to
						RouteRequestResult.GeometricallyImpossible(
							geometric,
							Denial.Geometric(
								DenialCode.GEOMETRICALLY_IMPOSSIBLE,
								geometric,
								reason = GeometricReason.REAR_FACING_START,
								candidateIndex = 0,
								count = 1
							)
						)
				},
				sample("DivergesFromHeldRoute") {
					PathReservationService.ReservationResult.DivergesFromHeldRoute(heldTarget = "doB2", reason = divergent) to
						RouteRequestResult.DivergesFromHeldRoute(
							"doB2",
							divergent,
							Denial.Plain(
								DenialCode.DIVERGES_FROM_HELD_ROUTE,
								divergent,
								conflictAt = ConflictElement(ConflictKind.ROUTE_END, "doB2"),
								alternatives = listOf("doB2")
							)
						)
				},
				// Issue #1465: only reservePlannedPath answers it, but the mapping is the same one.
				sample("PreconditionChanged", ::preconditionChangedSample)
			)
		}

		/** The Issue #1465 row of [reservationResultSamples]: a section held by `T2`, N=7, D=9. */
		private fun preconditionChangedSample(): Pair<PathReservationService.ReservationResult, RouteRequestResult> {
			val change = PreconditionChange(PreconditionChangeKind.SECTION, "(1,1)-(2,1)", holder = "T2")
			val reason = "Precondition changed between tick 7 and tick 9: section (1,1)-(2,1) is held by train 'T2'"
			return PathReservationService.ReservationResult.PreconditionChanged(7L, 9L, change, reason) to
				RouteRequestResult.PreconditionChanged(
					"T1",
					"A",
					"B",
					7L,
					9L,
					Denial.PreconditionChanged(
						DenialCode.PRECONDITION_CHANGED,
						reason,
						blockedBy = listOf("T2"),
						conflictAt = ConflictElement(ConflictKind.SECTION, "(1,1)-(2,1)", "T2"),
						n = 7L,
						d = 9L
					)
				)
		}
	}
}
