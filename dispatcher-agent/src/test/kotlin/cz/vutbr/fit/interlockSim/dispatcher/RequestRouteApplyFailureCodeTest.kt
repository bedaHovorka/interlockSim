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

import ai.koog.agents.core.agent.AIAgent
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.RailwayNetGrid
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.RoutingServices
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgentImpl
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.testutil.admitting
import cz.vutbr.fit.interlockSim.testutil.coversEverySealedSubclassOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * Regression tests proving [DispatchDecisionApplier]'s `RequestRoute` path reports the correct
 * [ApplyFailureCode] for every [RouteRequestResult] subtype, not just `Reserved`.
 *
 * Before this fix, `applyDecision`'s `RequestRoute` branch always returned `true` regardless of
 * outcome, so [ApplyFailureCode.ALL_PATHS_BLOCKED]/[ApplyFailureCode.CONFLICT]/
 * [ApplyFailureCode.NO_ROUTE_EXISTS] were never constructed by [ActionOutcomeSink.onActionOutcome]
 * — dead enum entries (SP2c.20 follow-up, Issue #843 acceptance criterion #10).
 *
 * `onDecisionApplied` firing behaviour must stay unchanged: it fires for all four outcomes,
 * since a `RequestRoute` attempt reaching the actuator is "applied" for GUI purposes regardless
 * of whether the route was actually reserved.
 *
 * ## End-to-end reachability (Issue #893 task A-R1b; Issue #834 task alpha-7a)
 *
 * The `…IsAppliedThenFailed` tests stub [NetworkActuatorPort] directly, proving only the applier's
 * *mapping*. The `…ThroughRealPort…` tests prove the same outcomes through a real
 * `DefaultNetworkActuatorPort` whose kernel ([PathReservationService]) is stubbed -- the construction
 * `DispatcherAgentModule` makes in production. Until Issue #1459 that port was facade-wired and these
 * tests stubbed the facade; the port now has one branch, so they stub the kernel result instead.
 *
 * Issue #893 made that true for the contiguity discriminant only. Until Issue #834 task alpha-7a
 * every *other* facade denial still collapsed to `RouteRequestResult.AllPathsBlocked(0)`, so the
 * `CONFLICT` and `NO_ROUTE_EXISTS` branches of [DispatchDecisionApplier] were green here yet
 * production-unreachable, and a permanently impossible request was reported to the model as
 * retryable contention -- inflating the bucket the sweep's invalid-output rate excludes while
 * deflating the one it counts. `noPathThroughRealPortIsNoRouteExists`,
 * `conflictThroughRealPortIsConflict` and
 * `allPathsBlockedThroughRealPortKeepsAttemptedPaths` close that gap for every cause.
 */
@DisplayName("DispatchDecisionApplier — RequestRoute ApplyFailureCode wiring (SP2c.20 follow-up)")
class RequestRouteApplyFailureCodeTest {
	private fun applierWithSink(
		networkActuator: NetworkActuatorPort,
		outcomes: MutableList<ActionOutcome>
	): Pair<DirectDecisionHandOff, DispatchDecisionApplier> {
		val queue = DirectDecisionHandOff()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = networkActuator,
				onApproveTrain = admitting(),
				actionOutcomeSink = ActionOutcomeSink { outcome -> outcomes.add(outcome) },
				routeTable = RouteTable.EMPTY
			)
		return queue to applier
	}

	// ── Task A-R1b helpers (Issue #893) ─────────────────────────────────────

	private fun mockInOut(name: String): DynamicInOut {
		val staticRef = mockk<InOut>(relaxed = true)
		every { staticRef.getName() } returns name
		return mockk<DynamicInOut>(relaxed = true).also {
			every { it.name } returns name
			every { it.staticRef } returns staticRef
		}
	}

	/**
	 * Builds a real [DefaultNetworkActuatorPort] whose kernel answers [reservation] for every request
	 * -- the same construction `DispatcherAgentModule` makes in production since Issue #1459 (one
	 * branch, no facade). "zA"/"doA1" are registered as InOuts so they resolve, matching the endpoint
	 * names every other test in this file already uses. The environment is a plain mock with no main
	 * process, so the train-id check of Issue #1459 is skipped here.
	 *
	 * @since Issue #893 (phase alpha, task A-R1b); kernel stub instead of a mocked facade since Issue #1459
	 */
	private fun realPort(reservation: PathReservationService.ReservationResult? = null): NetworkActuatorPort {
		val grid = mockk<RailwayNetGrid<Cell>>(relaxed = true)
		every { grid.cols } returns 0
		every { grid.rows } returns 0
		val service = mockk<PathReservationService>(relaxed = true)
		if (reservation != null) every { service.reservePath(any(), any(), any()) } returns reservation
		val routingServices = mockk<RoutingServices>(relaxed = true)
		every { routingServices.getPathReservationService() } returns service
		val env = mockk<SimulationEnvironment>(relaxed = true)
		every { env.getInOuts() } returns listOf(mockInOut("zA"), mockInOut("doA1"))
		every { env.getRailWayNetGrid() } returns grid
		every { env.getRoutingServices() } returns routingServices
		return DefaultNetworkActuatorPort(env = env)
	}

	// ── One exhaustive port → applier mapping (Issue #968, owner ruling D7) ──

	/**
	 * Issue #968: [DispatchDecisionApplier]'s `applyRequestRoute` is the one mapping across the
	 * port → applier boundary, an exhaustive `when` over [RouteRequestResult] with no `else`.
	 * This table pins the [ApplyFailureCode] each subtype yields (`null` for `Reserved`);
	 * [failureCodeTableCoversEveryRouteRequestResultSubtype] makes a new subtype fail here until
	 * it is named.
	 */
	@ParameterizedTest(name = "{0} -> {1}")
	@MethodSource("cz.vutbr.fit.interlockSim.dispatcher.RequestRouteApplyFailureCodeTest#failureCodeTable")
	@DisplayName("each RouteRequestResult subtype yields its ApplyFailureCode")
	fun eachRouteRequestResultYieldsItsFailureCode(
		result: RouteRequestResult,
		expected: ApplyFailureCode?,
		expectedDenial: DenialCode?
	) {
		val networkActuator = mockk<NetworkActuatorPort>(relaxed = true)
		every { networkActuator.requestRoute(any(), any(), any()) } returns result
		val outcomes = mutableListOf<ActionOutcome>()
		val (queue, applier) = applierWithSink(networkActuator, outcomes)

		queue.postAll(listOf(HighLevelCommand.RequestRoute("T1", "zA", "doA1")), ActionAuthor.LLM)
		applier.onControlStep()

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().applyFailure).isEqualTo(expected)
		// Issue #1464 PR-B: the port's denial reaches the outcome whole, rich payload included.
		assertThat(outcomes.first().denial?.code).isEqualTo(expectedDenial)
		assertThat(outcomes.first().denial).isEqualTo((result as? RouteRequestResult.Denied)?.denial)
		// Issue #960: the applier routes the call through the shared core helper; the actuator
		// must still be asked exactly once per applied decision.
		verify(exactly = 1) { networkActuator.requestRoute("T1", "zA", "doA1") }
	}

	@Test
	@DisplayName("the failure-code table covers every RouteRequestResult subtype")
	fun failureCodeTableCoversEveryRouteRequestResultSubtype() {
		assertThat(failureCodeTable().map { it.get()[0] as RouteRequestResult })
			.coversEverySealedSubclassOf(RouteRequestResult::class)
	}

	@Test
	@DisplayName("Reserved -> phase APPLIED, applyFailure null, onDecisionApplied fires")
	fun reservedIsApplied() {
		val networkActuator = mockk<NetworkActuatorPort>(relaxed = true)
		every { networkActuator.requestRoute(any(), any(), any()) } returns RouteRequestResult.Reserved("T1", 2)
		val outcomes = mutableListOf<ActionOutcome>()
		var decisionAppliedCount = 0
		val queue = DirectDecisionHandOff()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = networkActuator,
				onApproveTrain = admitting(),
				onDecisionApplied = { decisionAppliedCount++ },
				actionOutcomeSink = ActionOutcomeSink { outcome -> outcomes.add(outcome) },
				routeTable = RouteTable.EMPTY
			)

		queue.postAll(listOf(HighLevelCommand.RequestRoute("T1", "zA", "doA1")), ActionAuthor.LLM)
		applier.onControlStep()

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().phase).isEqualTo(ActionPhase.APPLIED)
		assertThat(outcomes.first().applyFailure).isNull()
		assertThat(decisionAppliedCount).isEqualTo(1)
	}

	@Test
	@DisplayName(
		"AllPathsBlocked -> phase APPLIED_THEN_FAILED, applyFailure ALL_PATHS_BLOCKED, onDecisionApplied still fires"
	)
	fun allPathsBlockedIsAppliedThenFailed() {
		val networkActuator = mockk<NetworkActuatorPort>(relaxed = true)
		every { networkActuator.requestRoute(any(), any(), any()) } returns RouteRequestResult.AllPathsBlocked(2)
		val outcomes = mutableListOf<ActionOutcome>()
		var decisionAppliedCount = 0
		val queue = DirectDecisionHandOff()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = networkActuator,
				onApproveTrain = admitting(),
				onDecisionApplied = { decisionAppliedCount++ },
				actionOutcomeSink = ActionOutcomeSink { outcome -> outcomes.add(outcome) },
				routeTable = RouteTable.EMPTY
			)

		queue.postAll(listOf(HighLevelCommand.RequestRoute("T1", "zA", "doA1")), ActionAuthor.LLM)
		applier.onControlStep()

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().phase).isEqualTo(ActionPhase.APPLIED_THEN_FAILED)
		assertThat(outcomes.first().applyFailure).isEqualTo(ApplyFailureCode.ALL_PATHS_BLOCKED)
		assertThat(decisionAppliedCount).isEqualTo(1)
	}

	@Test
	@DisplayName("Conflict -> phase APPLIED_THEN_FAILED, applyFailure CONFLICT, onDecisionApplied still fires")
	fun conflictIsAppliedThenFailed() {
		val networkActuator = mockk<NetworkActuatorPort>(relaxed = true)
		every { networkActuator.requestRoute(any(), any(), any()) } returns
			RouteRequestResult.Conflict("blockX", "T2")
		val outcomes = mutableListOf<ActionOutcome>()
		var decisionAppliedCount = 0
		val queue = DirectDecisionHandOff()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = networkActuator,
				onApproveTrain = admitting(),
				onDecisionApplied = { decisionAppliedCount++ },
				actionOutcomeSink = ActionOutcomeSink { outcome -> outcomes.add(outcome) },
				routeTable = RouteTable.EMPTY
			)

		queue.postAll(listOf(HighLevelCommand.RequestRoute("T1", "zA", "doA1")), ActionAuthor.LLM)
		applier.onControlStep()

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().phase).isEqualTo(ActionPhase.APPLIED_THEN_FAILED)
		assertThat(outcomes.first().applyFailure).isEqualTo(ApplyFailureCode.CONFLICT)
		assertThat(decisionAppliedCount).isEqualTo(1)
	}

	@Test
	@DisplayName("NoRouteExists -> phase APPLIED_THEN_FAILED, applyFailure NO_ROUTE_EXISTS, onDecisionApplied still fires")
	fun noRouteExistsIsAppliedThenFailed() {
		val networkActuator = mockk<NetworkActuatorPort>(relaxed = true)
		every { networkActuator.requestRoute(any(), any(), any()) } returns
			RouteRequestResult.NoRouteExists("zA", "doA1")
		val outcomes = mutableListOf<ActionOutcome>()
		var decisionAppliedCount = 0
		val queue = DirectDecisionHandOff()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = networkActuator,
				onApproveTrain = admitting(),
				onDecisionApplied = { decisionAppliedCount++ },
				actionOutcomeSink = ActionOutcomeSink { outcome -> outcomes.add(outcome) },
				routeTable = RouteTable.EMPTY
			)

		queue.postAll(listOf(HighLevelCommand.RequestRoute("T1", "zA", "doA1")), ActionAuthor.LLM)
		applier.onControlStep()

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().phase).isEqualTo(ActionPhase.APPLIED_THEN_FAILED)
		assertThat(outcomes.first().applyFailure).isEqualTo(ApplyFailureCode.NO_ROUTE_EXISTS)
		assertThat(decisionAppliedCount).isEqualTo(1)
	}

	/**
	 * Issue #973: a refusal that never reached pathfinding (an endpoint the kernel could not
	 * resolve) is counted under its own code, not under [ApplyFailureCode.NO_ROUTE_EXISTS], which
	 * now means only "the topology was searched and holds no path". The published outcome names
	 * the unresolved endpoint so the model learns which name to correct.
	 */
	@Test
	@DisplayName(
		"UnresolvedEndpoint -> APPLIED_THEN_FAILED, applyFailure UNRESOLVED_ENDPOINT, outcome names the endpoint"
	)
	fun unresolvedEndpointIsAppliedThenFailed() {
		val networkActuator = mockk<NetworkActuatorPort>(relaxed = true)
		every { networkActuator.requestRoute(any(), any(), any()) } returns
			RouteRequestResult.UnresolvedEndpoint("Nope")

		val (outcomes, published) = applyThroughPort(networkActuator, "Nope", "InOut-B")

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().phase).isEqualTo(ActionPhase.APPLIED_THEN_FAILED)
		assertThat(outcomes.first().applyFailure).isEqualTo(ApplyFailureCode.UNRESOLVED_ENDPOINT)
		assertThat(published).hasSize(1)
		assertThat(published.first()).isInstanceOf(AppliedOutcome.UnresolvedEndpoint::class)
		val unresolved = published.first() as AppliedOutcome.UnresolvedEndpoint
		assertThat(unresolved.trainId).isEqualTo("T1")
		assertThat(unresolved.fromEndpointName).isEqualTo("Nope")
		assertThat(unresolved.toEndpointName).isEqualTo("InOut-B")
		assertThat(unresolved.endpointName).isEqualTo("Nope")
	}

	/**
	 * Issue #973, owner choice 2026-10-03: an endpoint name that does not exist in the network no
	 * longer throws out of the real [DefaultNetworkActuatorPort]. It is reported as
	 * [ApplyFailureCode.UNRESOLVED_ENDPOINT], never as `DROPPED_INVALID`, and the rendered prompt
	 * names the endpoint (the former facade-wired twin of this test, merged here by Issue #1459).
	 */
	@Test
	@DisplayName("an unknown endpoint through a real port -> UNRESOLVED_ENDPOINT, not DROPPED_INVALID")
	fun unknownEndpointThroughRealPortIsUnresolvedEndpoint() {
		val (outcomes, published) = applyThroughPort(realPort(), "ghost", "doA1")

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().applyFailure).isEqualTo(ApplyFailureCode.UNRESOLVED_ENDPOINT)
		val unresolved = published.single() as AppliedOutcome.UnresolvedEndpoint
		assertThat(unresolved.endpointName).isEqualTo("ghost")
		assertThat(renderPrompt(unresolved)).contains("endpoint 'ghost' does not exist on this network.")
	}

	/**
	 * Issue #1459 (ADR part 1b O2, owner ruling O6): a route request for a train the simulation does
	 * not know comes back as [RouteRequestResult.UnknownTrain]. Since Issue #1464 PR-B (ruling R2.1) its
	 * denial is the commit code [DenialCode.UNRESOLVED_TRAIN], counted only in the typed run JSON keys and
	 * no longer under [ApplyFailureCode.DROPPED_INVALID]; the applier still publishes the matching
	 * [AppliedOutcome.DroppedInvalid] naming the train (its text is unchanged).
	 */
	@Test
	@DisplayName("UnknownTrain -> APPLIED_THEN_FAILED, UNRESOLVED_TRAIN, AppliedOutcome.DroppedInvalid naming the train")
	fun unknownTrainIsUnresolvedTrain() {
		val networkActuator = mockk<NetworkActuatorPort>(relaxed = true)
		every { networkActuator.requestRoute(any(), any(), any()) } returns RouteRequestResult.UnknownTrain("T1")

		val (outcomes, published) = applyThroughPort(networkActuator, "zA", "doA1")

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().phase).isEqualTo(ActionPhase.APPLIED_THEN_FAILED)
		assertThat(outcomes.first().applyFailure).isNull()
		assertThat(outcomes.first().denial?.code).isEqualTo(DenialCode.UNRESOLVED_TRAIN)
		val dropped = published.single() as AppliedOutcome.DroppedInvalid
		assertThat(dropped.commandType).isEqualTo("request_route")
		assertThat(dropped.trainId).isEqualTo("T1")
		assertThat(dropped.message).contains("Unknown train 'T1'")
	}

	/** Issue #1459: a refused `ReservePath` for an unknown train is counted under the same code. */
	@Test
	@DisplayName("ReservePath for an unknown train -> APPLIED_THEN_FAILED, UNRESOLVED_TRAIN")
	fun reservePathForAnUnknownTrainIsUnresolvedTrain() {
		val networkActuator = mockk<NetworkActuatorPort>(relaxed = true)
		every { networkActuator.requestRoute(any(), any(), any()) } returns RouteRequestResult.UnknownTrain("T1")
		val outcomes = mutableListOf<ActionOutcome>()
		val (queue, applier) = applierWithSink(networkActuator, outcomes)

		queue.postAll(listOf(HighLevelCommand.ReservePath("T1", "zA", "doA1")), ActionAuthor.RULE_BASED)
		applier.onControlStep()

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().applyFailure).isNull()
		assertThat(outcomes.first().denial?.code).isEqualTo(DenialCode.UNRESOLVED_TRAIN)
	}

	/**
	 * The contiguity rejection (Issue #893, task A-R1) must be countable on its own.
	 *
	 * `DefaultPathReservationService.reservePath` now refuses a route whose start is not
	 * contiguous with the requesting train's footprint. That is an **LLM output error** — the
	 * dispatcher asked for track somewhere the train is not — whereas
	 * [ApplyFailureCode.ALL_PATHS_BLOCKED] is ordinary network contention that a correctly
	 * cautious agent produces all the time and that SP2c.20's gate deliberately excludes from
	 * the invalid-output rate. Folding the two together would make the defect this task fixes
	 * invisible in exactly the metric built to find it.
	 */
	@Test
	@DisplayName("OriginNotContiguous -> phase APPLIED_THEN_FAILED, applyFailure ORIGIN_NOT_CONTIGUOUS")
	fun originNotContiguousIsAppliedThenFailed() {
		val networkActuator = mockk<NetworkActuatorPort>(relaxed = true)
		every { networkActuator.requestRoute(any(), any(), any()) } returns
			RouteRequestResult.OriginNotContiguous("zA", "T1 holds no block bounded by 'zA'")
		val outcomes = mutableListOf<ActionOutcome>()
		var decisionAppliedCount = 0
		val queue = DirectDecisionHandOff()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = networkActuator,
				onApproveTrain = admitting(),
				onDecisionApplied = { decisionAppliedCount++ },
				actionOutcomeSink = ActionOutcomeSink { outcome -> outcomes.add(outcome) },
				routeTable = RouteTable.EMPTY
			)

		queue.postAll(listOf(HighLevelCommand.RequestRoute("T1", "zA", "doA1")), ActionAuthor.LLM)
		applier.onControlStep()

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().phase).isEqualTo(ActionPhase.APPLIED_THEN_FAILED)
		assertThat(outcomes.first().applyFailure).isEqualTo(ApplyFailureCode.ORIGIN_NOT_CONTIGUOUS)
		assertThat(decisionAppliedCount).isEqualTo(1)
	}

	/**
	 * Task A-R1b (Issue #893): the discriminant must survive the real port too, not just a
	 * directly-mocked [NetworkActuatorPort] as in [originNotContiguousIsAppliedThenFailed] above.
	 * Before that fix every denial reaching the (then facade-wired) production port collapsed to
	 * `RouteRequestResult.AllPathsBlocked(0)` regardless of the kernel's actual reason, so this
	 * scenario reached the applier as `ALL_PATHS_BLOCKED` /
	 * [cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome.Blocked] instead of
	 * `ORIGIN_NOT_CONTIGUOUS` / [AppliedOutcome.OriginNotContiguous]. Since Issue #1459 the kernel
	 * result is stubbed instead of a facade.
	 */
	@Test
	@DisplayName(
		"OriginNotContiguous through a real NetworkActuatorPort -> ORIGIN_NOT_CONTIGUOUS " +
			"+ AppliedOutcome.OriginNotContiguous carrying the reason"
	)
	fun originNotContiguousThroughRealPortIsAppliedThenFailed() {
		val reason = "T1 holds no block bounded by 'zA'; legal origins: doA1"
		val networkActuator =
			realPort(PathReservationService.ReservationResult.NonContiguousStart(startName = "zA", reason = reason))

		val correlationMap = CommandCorrelationMap()
		val outcomeChannel = AppliedOutcomeChannel()
		val queue = DirectDecisionHandOff(correlationMap)
		val outcomes = mutableListOf<ActionOutcome>()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = networkActuator,
				onApproveTrain = admitting(),
				correlationMap = correlationMap,
				outcomeSink = outcomeChannel,
				actionOutcomeSink = ActionOutcomeSink { outcome -> outcomes.add(outcome) },
				routeTable = RouteTable.EMPTY
			)

		queue.postAll(listOf(HighLevelCommand.RequestRoute("T1", "zA", "doA1")), ActionAuthor.LLM)
		applier.onControlStep()

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().phase).isEqualTo(ActionPhase.APPLIED_THEN_FAILED)
		assertThat(outcomes.first().applyFailure).isEqualTo(ApplyFailureCode.ORIGIN_NOT_CONTIGUOUS)

		val published = outcomeChannel.drainSince(0L)
		assertThat(published).hasSize(1)
		assertThat(published.first()).isInstanceOf(AppliedOutcome.OriginNotContiguous::class)
		val originOutcome = published.first() as AppliedOutcome.OriginNotContiguous
		assertThat(originOutcome.trainId).isEqualTo("T1")
		assertThat(originOutcome.fromEndpointName).isEqualTo("zA")
		assertThat(originOutcome.toEndpointName).isEqualTo("doA1")
		assertThat(originOutcome.reason).isEqualTo(reason)
	}

	/**
	 * Issue #903: a candidate that is permanently geometrically impossible (rear-facing START or
	 * an unconfigurable switch) must reach the applier as its own [ApplyFailureCode], distinct
	 * from ordinary contention ([ApplyFailureCode.ALL_PATHS_BLOCKED]) — otherwise the dispatcher
	 * would keep retrying an identical request that can never succeed. This test pins only the
	 * applier's mapping.
	 */
	@Test
	@DisplayName(
		"GeometricallyImpossible -> APPLIED_THEN_FAILED, applyFailure GEOMETRICALLY_IMPOSSIBLE, onDecisionApplied fires"
	)
	fun geometricallyImpossibleIsAppliedThenFailed() {
		val networkActuator = mockk<NetworkActuatorPort>(relaxed = true)
		every { networkActuator.requestRoute(any(), any(), any()) } returns
			RouteRequestResult.GeometricallyImpossible(
				"Switch along candidate 0 could not be configured for the requested route"
			)
		val outcomes = mutableListOf<ActionOutcome>()
		var decisionAppliedCount = 0
		val queue = DirectDecisionHandOff()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = networkActuator,
				onApproveTrain = admitting(),
				onDecisionApplied = { decisionAppliedCount++ },
				actionOutcomeSink = ActionOutcomeSink { outcome -> outcomes.add(outcome) },
				routeTable = RouteTable.EMPTY
			)

		queue.postAll(listOf(HighLevelCommand.RequestRoute("T1", "zA", "doA1")), ActionAuthor.LLM)
		applier.onControlStep()

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().phase).isEqualTo(ActionPhase.APPLIED_THEN_FAILED)
		assertThat(outcomes.first().applyFailure).isEqualTo(ApplyFailureCode.GEOMETRICALLY_IMPOSSIBLE)
		assertThat(decisionAppliedCount).isEqualTo(1)
	}

	/**
	 * Issue #1066: a candidate that diverges from the route the train already holds must reach the
	 * applier as its own [ApplyFailureCode], not as ordinary contention ([ApplyFailureCode.ALL_PATHS_BLOCKED])
	 * -- otherwise the dispatcher is told to retry a request that can never succeed.
	 */
	@Test
	@DisplayName(
		"DivergesFromHeldRoute -> APPLIED_THEN_FAILED, applyFailure DIVERGES_FROM_HELD_ROUTE, onDecisionApplied fires"
	)
	fun divergesFromHeldRouteIsAppliedThenFailed() {
		val networkActuator = mockk<NetworkActuatorPort>(relaxed = true)
		every { networkActuator.requestRoute(any(), any(), any()) } returns
			RouteRequestResult.DivergesFromHeldRoute("doB2", "new path starts at zA but the stored path ends at doB2")
		val outcomes = mutableListOf<ActionOutcome>()
		var decisionAppliedCount = 0
		val queue = DirectDecisionHandOff()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = networkActuator,
				onApproveTrain = admitting(),
				onDecisionApplied = { decisionAppliedCount++ },
				actionOutcomeSink = ActionOutcomeSink { outcome -> outcomes.add(outcome) },
				routeTable = RouteTable.EMPTY
			)

		queue.postAll(listOf(HighLevelCommand.RequestRoute("T1", "zA", "doB1")), ActionAuthor.LLM)
		applier.onControlStep()

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().phase).isEqualTo(ActionPhase.APPLIED_THEN_FAILED)
		assertThat(outcomes.first().applyFailure).isEqualTo(ApplyFailureCode.DIVERGES_FROM_HELD_ROUTE)
		assertThat(decisionAppliedCount).isEqualTo(1)
	}

	// ── Issue #834 task alpha-7a: every kernel result survives the real port ─────

	/**
	 * Drives one `RequestRoute` decision through a **real** [DefaultNetworkActuatorPort] whose kernel
	 * answers [reservation], and returns the resulting `(ActionOutcome list, AppliedOutcome list)`.
	 *
	 * This is the construction `DispatcherAgentModule` makes in production, so a code that only the
	 * applier's own `when` can produce (as the sibling tests above stub it) is not evidence that the
	 * code is reachable at all — that is exactly the dead-path problem Issue #834 task alpha-7a
	 * fixes. Until Issue #1459 this stubbed a facade denial; it now stubs the kernel result.
	 */
	private fun applyThroughRealPort(
		reservation: PathReservationService.ReservationResult
	): Pair<List<ActionOutcome>, List<AppliedOutcome>> = applyThroughPort(realPort(reservation), "zA", "doA1")

	/** Applies one `RequestRoute` for train "T1" through [port] and returns what the applier reported and published. */
	private fun applyThroughPort(
		port: NetworkActuatorPort,
		from: String,
		to: String
	): Pair<List<ActionOutcome>, List<AppliedOutcome>> {
		val correlationMap = CommandCorrelationMap()
		val outcomeChannel = AppliedOutcomeChannel()
		val queue = DirectDecisionHandOff(correlationMap)
		val outcomes = mutableListOf<ActionOutcome>()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = port,
				onApproveTrain = admitting(),
				correlationMap = correlationMap,
				outcomeSink = outcomeChannel,
				actionOutcomeSink = ActionOutcomeSink { outcome -> outcomes.add(outcome) },
				routeTable = RouteTable.EMPTY
			)

		queue.postAll(listOf(HighLevelCommand.RequestRoute("T1", from, to)), ActionAuthor.LLM)
		applier.onControlStep()

		return outcomes to outcomeChannel.drainSince(0L)
	}

	/**
	 * Test F-a (Issue #834): `ReservationResult.NoPathExists` reaches the applier as
	 * [ApplyFailureCode.NO_ROUTE_EXISTS] through the real port.
	 *
	 * Before this fix, [DispatchDecisionApplier]'s `NoRouteExists` branch was
	 * production-unreachable: every facade denial except the contiguity one collapsed to
	 * `RouteRequestResult.AllPathsBlocked(0)`, so a permanently impossible request was reported to
	 * the model as retryable contention **and** excluded from the invalid-output rate that Issue
	 * #834's sweep ranks parameter cells on.
	 */
	@Test
	@DisplayName("NoPathExists through a real port -> NO_ROUTE_EXISTS + AppliedOutcome.NoRoute")
	fun noPathThroughRealPortIsNoRouteExists() {
		val (outcomes, published) = applyThroughRealPort(PathReservationService.ReservationResult.NoPathExists())

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().phase).isEqualTo(ActionPhase.APPLIED_THEN_FAILED)
		assertThat(outcomes.first().applyFailure).isEqualTo(ApplyFailureCode.NO_ROUTE_EXISTS)

		assertThat(published).hasSize(1)
		assertThat(published.first()).isInstanceOf(AppliedOutcome.NoRoute::class)
		val noRoute = published.first() as AppliedOutcome.NoRoute
		assertThat(noRoute.trainId).isEqualTo("T1")
		assertThat(noRoute.fromEndpointName).isEqualTo("zA")
		assertThat(noRoute.toEndpointName).isEqualTo("doA1")
	}

	/**
	 * Test F-b (Issue #834): `ReservationResult.Conflict` reaches the applier as
	 * [ApplyFailureCode.CONFLICT] through the real port, with the conflicting block and
	 * its owner intact — so the dispatcher can wait for that specific train instead of retrying
	 * blindly. Both payloads were discarded before this fix.
	 */
	@Test
	@DisplayName("Conflict through a real port -> CONFLICT + AppliedOutcome.Conflicted")
	fun conflictThroughRealPortIsConflict() {
		val block = mockk<DynamicTrackBlock>(relaxed = true).also { every { it.name } returns "U7" }
		val (outcomes, published) = applyThroughRealPort(PathReservationService.ReservationResult.Conflict(block, "T2"))

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().phase).isEqualTo(ActionPhase.APPLIED_THEN_FAILED)
		assertThat(outcomes.first().applyFailure).isEqualTo(ApplyFailureCode.CONFLICT)

		assertThat(published).hasSize(1)
		assertThat(published.first()).isInstanceOf(AppliedOutcome.Conflicted::class)
		val conflicted = published.first() as AppliedOutcome.Conflicted
		assertThat(conflicted.blockName).isEqualTo("U7")
		assertThat(conflicted.existingOwner).isEqualTo("T2")
	}

	/**
	 * Test F-c (Issue #834): the real candidate-path count survives all the way into the prompt
	 * the LLM dispatcher actually reads.
	 *
	 * The old collapse rendered *"REFUSED — all paths blocked (0 path(s) attempted)"* — a number
	 * that contradicts [cz.vutbr.fit.interlockSim.ports.RouteRequestResult.AllPathsBlocked]'s own
	 * contract ("number of topological candidate paths that were checked") and tells the model
	 * nothing about how contended the route actually is. `n != 0` is asserted explicitly.
	 */
	@Test
	@DisplayName("AllPathsBlocked(n) through a real port keeps n != 0, into the rendered prompt line")
	fun allPathsBlockedThroughRealPortKeepsAttemptedPaths() {
		val (outcomes, published) = applyThroughRealPort(PathReservationService.ReservationResult.AllPathsBlocked(3))

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().applyFailure).isEqualTo(ApplyFailureCode.ALL_PATHS_BLOCKED)

		assertThat(published).hasSize(1)
		assertThat(published.first()).isInstanceOf(AppliedOutcome.Blocked::class)
		val blocked = published.first() as AppliedOutcome.Blocked
		assertThat(blocked.attemptedPaths).isEqualTo(3)
		assertThat(blocked.attemptedPaths).isNotEqualTo(0)

		// ... and the same count reaches the model, replacing the "(0 path(s) attempted)" line.
		val prompt = renderPrompt(blocked)
		assertThat(prompt).contains("3 path(s) attempted")
		assertThat(prompt).doesNotContain("0 path(s) attempted")
	}

	/**
	 * Issue #1066 review round (PR #1082): the DivergesFromHeldRoute branch must survive the real
	 * port too — the construction `DispatcherAgentModule` makes in production. The stubbed test above
	 * only proves the applier's own `when` can produce the code; this test proves the kernel's
	 * `DivergesFromHeldRoute` survives `DefaultNetworkActuatorPort` into
	 * [AppliedOutcome.DivergesFromHeldRoute] with the held target and the reason intact, so the model
	 * learns the extension/cancel guidance instead of a retryable "blocked".
	 */
	@Test
	@DisplayName(
		"DivergesFromHeldRoute through a real port -> DIVERGES_FROM_HELD_ROUTE + outcome carries heldTarget and reason"
	)
	fun divergesFromHeldRouteThroughRealPortPublishesGuidanceOutcome() {
		val reason = "new path starts at zA but the stored path ends at doB2"
		val (outcomes, published) =
			applyThroughRealPort(PathReservationService.ReservationResult.DivergesFromHeldRoute("doB2", reason))

		assertThat(outcomes).hasSize(1)
		assertThat(outcomes.first().phase).isEqualTo(ActionPhase.APPLIED_THEN_FAILED)
		assertThat(outcomes.first().applyFailure).isEqualTo(ApplyFailureCode.DIVERGES_FROM_HELD_ROUTE)

		assertThat(published).hasSize(1)
		assertThat(published.first()).isInstanceOf(AppliedOutcome.DivergesFromHeldRoute::class)
		val divergent = published.first() as AppliedOutcome.DivergesFromHeldRoute
		assertThat(divergent.trainId).isEqualTo("T1")
		assertThat(divergent.fromEndpointName).isEqualTo("zA")
		assertThat(divergent.toEndpointName).isEqualTo("doA1")
		assertThat(divergent.heldTarget).isEqualTo("doB2")
		assertThat(divergent.reason).isEqualTo(reason)

		// The rendered prompt must carry the Issue #1066 guidance, not a bare retryable "blocked".
		val prompt = renderPrompt(divergent)
		assertThat(prompt).contains("extend from doB2 or cancel the route first")
	}

	/**
	 * Issue #1465 (ruling R3.4): a stale plan refused at the drain publishes an
	 * [AppliedOutcome.PreconditionChanged] carrying the port's typed denial whole -- the changed element,
	 * the blocking train and the ticks N and D -- so a re-planner reads them off the outcome channel.
	 */
	@Test
	@DisplayName("PreconditionChanged -> the outcome carries the full typed denial (conflictAt, blockedBy, N, D)")
	fun preconditionChangedOutcomeCarriesTheTypedDenial() {
		val denial =
			Denial.PreconditionChanged(
				DenialCode.PRECONDITION_CHANGED,
				"Precondition changed between tick 7 and tick 9: switch vA is claimed by train 'T2' in MAIN; " +
					"the route needs BRANCH",
				blockedBy = listOf("T2"),
				conflictAt =
					ConflictElement(
						ConflictKind.SWITCH,
						"vA",
						holder = "T2",
						held = RailSwitch.Conf.MAIN,
						required = RailSwitch.Conf.BRANCH
					),
				n = 7L,
				d = 9L
			)
		val port = mockk<NetworkActuatorPort>(relaxed = true)
		every { port.requestRoute(any(), any(), any()) } returns
			RouteRequestResult.PreconditionChanged("T1", "zA", "doA1", 7L, 9L, denial)

		val (outcomes, published) = applyThroughPort(port, "zA", "doA1")

		assertThat(outcomes.single().denial).isEqualTo(denial)
		val outcome = published.single() as AppliedOutcome.PreconditionChanged
		assertThat(outcome.denial).isEqualTo(denial)
		assertThat(outcome.denial.conflictAt).isEqualTo(denial.conflictAt)
		assertThat(outcome.denial.blockedBy).isEqualTo(listOf("T2"))
		assertThat(outcome.denial.n).isEqualTo(7L)
		assertThat(outcome.denial.d).isEqualTo(9L)
		assertThat(outcome.reason).isEqualTo(denial.detail)
	}

	/**
	 * Renders [outcome] exactly the way the live path does: [KoogDispatchAgentImpl] drains its
	 * [AppliedOutcomeFeed] while building the user prompt. The `AIAgent` is mocked so no LLM is
	 * contacted; only the prompt text it would have received is captured.
	 */
	private fun renderPrompt(outcome: AppliedOutcome): String {
		val channel = AppliedOutcomeChannel()
		channel.publish(outcome)
		val aiAgent = mockk<AIAgent<String, String>>()
		val prompts = mutableListOf<String>()
		coEvery { aiAgent.run(any(), null) } answers {
			prompts.add(firstArg())
			"done"
		}
		val agent = KoogDispatchAgentImpl(aiAgent, outcomeFeed = channel)
		runBlocking {
			agent.decideAsync(
				DispatchObservation(
					snapshot = SimulationSnapshot.EMPTY,
					unapprovedTrains = emptyList(),
					innerBlockInputs = emptyList(),
					outerBlockInputs = emptyList()
				)
			)
		}
		return prompts.single()
	}

	companion object {
		@JvmStatic
		fun failureCodeTable(): List<Arguments> =
			listOf(
				Arguments.of(RouteRequestResult.Reserved("T1", 2), null, null),
				Arguments.of(
					RouteRequestResult.NoRouteExists("zA", "doA1"),
					ApplyFailureCode.NO_ROUTE_EXISTS,
					DenialCode.NO_ROUTE_EXISTS
				),
				// Issue #1464 PR-B: an over-budget search has its own code and no legacy name.
				Arguments.of(
					RouteRequestResult.RouteSearchInconclusive(
						"zA",
						"doA1",
						Denial.Plain(DenialCode.ROUTE_SEARCH_INCONCLUSIVE, "over budget", alternatives = listOf("S2"))
					),
					null,
					DenialCode.ROUTE_SEARCH_INCONCLUSIVE
				),
				Arguments.of(
					RouteRequestResult.UnresolvedEndpoint("doA1"),
					ApplyFailureCode.UNRESOLVED_ENDPOINT,
					DenialCode.UNRESOLVED_ENDPOINT
				),
				Arguments.of(
					RouteRequestResult.AllPathsBlocked(3),
					ApplyFailureCode.ALL_PATHS_BLOCKED,
					DenialCode.ALL_PATHS_BLOCKED
				),
				Arguments.of(RouteRequestResult.Conflict("U7", "T2"), ApplyFailureCode.CONFLICT, DenialCode.CONFLICT),
				Arguments.of(
					RouteRequestResult.OriginNotContiguous("zA", "T1 holds no block bounded by 'zA'"),
					ApplyFailureCode.ORIGIN_NOT_CONTIGUOUS,
					DenialCode.ORIGIN_NOT_CONTIGUOUS
				),
				Arguments.of(
					RouteRequestResult.GeometricallyImpossible("START semaphore faces away"),
					ApplyFailureCode.GEOMETRICALLY_IMPOSSIBLE,
					DenialCode.GEOMETRICALLY_IMPOSSIBLE
				),
				Arguments.of(
					RouteRequestResult.DivergesFromHeldRoute("doB2", "diverges"),
					ApplyFailureCode.DIVERGES_FROM_HELD_ROUTE,
					DenialCode.DIVERGES_FROM_HELD_ROUTE
				),
				// Issue #1464 PR-B (ruling R2.1): the port's unknown train is UNRESOLVED_TRAIN, no longer DROPPED_INVALID.
				Arguments.of(RouteRequestResult.UnknownTrain("T1"), null, DenialCode.UNRESOLVED_TRAIN),
				// Issue #1465: a stale plan refused at the drain; a new code, so no legacy name.
				Arguments.of(
					RouteRequestResult.PreconditionChanged(
						"T1",
						"zA",
						"doA1",
						7L,
						9L,
						Denial.PreconditionChanged(
							DenialCode.PRECONDITION_CHANGED,
							"Precondition changed between tick 7 and tick 9: section (1,1)-(2,1) is held by train 'T2'",
							blockedBy = listOf("T2"),
							conflictAt = ConflictElement(ConflictKind.SECTION, "(1,1)-(2,1)", "T2"),
							n = 7L,
							d = 9L
						)
					),
					null,
					DenialCode.PRECONDITION_CHANGED
				)
			)
	}
}
