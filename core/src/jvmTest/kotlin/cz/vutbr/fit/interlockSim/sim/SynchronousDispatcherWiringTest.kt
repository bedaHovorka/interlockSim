package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.InlineCommandPipeline
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.NetworkCommandExecutor
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.util.cellsOfType
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tests the SP1.7 tool-driven [DispatchDecision] branches ([DispatchDecision.SetSignalAspect],
 * [DispatchDecision.SetSwitchPosition], [DispatchDecision.ReleaseRoute],
 * [DispatchDecision.RequestRoute]) added to [applyDecision] to fix the exhaustiveness gap that
 * broke the `:core` build (Issue #774 follow-up).
 *
 * [RuleBasedDispatcher.decide] never emits these four subtypes today, so a full
 * [wireSynchronousDispatcher] run cannot reach them — each test instead drives a real
 * [ShuntingLoop.controlStepListener] that calls the wiring's `applyDecision` directly with a fabricated
 * decision, keeping every actuator-port call on the kDisco simulation thread as required by
 * [DefaultNetworkActuatorPort]'s thread-safety contract.
 *
 * @since Issue #774 (SP1.7 — Goal 10 threading contract), build-fix follow-up
 */
@DisplayName("SynchronousDispatcherWiring SP1.7 tool-driven decisions (#774)")
@Tag("integration-test")
class SynchronousDispatcherWiringTest : KoinTestBase() {
	/**
	 * One decision through the synchronous wiring's path since Issue #1480: its own inline pipeline (the
	 * translator, the low-level queue and the drain) against the tick's published snapshot.
	 */
	private fun applyDecision(
		decision: DispatchDecision,
		loop: ShuntingLoop,
		context: DefaultSimulationContext,
		actuatorPort: DefaultNetworkActuatorPort
	) = applyDecision(
		decision,
		loop,
		actuatorPort,
		// One pipeline per loop, as a wiring builds it (Issue #1582: building one installs a hold port).
		pipelines.getOrPut(loop) { inlinePipeline(loop, context, actuatorPort, RouteTable.EMPTY) {} },
		loop.latestDispatchLoopSnapshot(),
		parentSeq = 0L
	)

	private val pipelines = IdentityHashMap<ShuntingLoop, InlineCommandPipeline>()

	private fun switchConf(
		context: DefaultSimulationContext,
		switchName: String
	): RailSwitch.Conf =
		context
			.getRailWayNetGrid()
			.cellsOfType<DynamicRailSwitch>()
			.first { it.name == switchName }
			.conf

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `SetSignalAspect applies the requested aspect to a real semaphore`() {
		val context = loadVyhybnaContext()
		context.getInOuts()
		val loop = ShuntingLoop(context, endTime = 0L)
		context.setMainProcess(loop)
		val actuatorPort = DefaultNetworkActuatorPort(env = context)
		val perceptionPort = DefaultNetworkPerceptionPort(env = context, activeTrains = { emptyList() })

		loop.controlStepListener =
			ControlStepListener {
				applyDecision(DispatchDecision.SetSignalAspect("zA", Signal.S40), loop, context, actuatorPort)
			}
		context.run()

		assertThat(perceptionPort.signalAspect("zA")?.signal).isEqualTo(Signal.S40)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `SetSignalAspect on an unknown semaphore does not throw`() {
		val context = loadVyhybnaContext()
		context.getInOuts()
		val loop = ShuntingLoop(context, endTime = 0L)
		context.setMainProcess(loop)
		val actuatorPort = DefaultNetworkActuatorPort(env = context)

		loop.controlStepListener =
			ControlStepListener {
				applyDecision(DispatchDecision.SetSignalAspect("doesNotExist", Signal.FREE), loop, context, actuatorPort)
			}
		context.run()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `SetSwitchPosition applies the requested position to a real switch`() {
		val context = loadVyhybnaContext()
		context.getInOuts()
		val loop = ShuntingLoop(context, endTime = 0L)
		context.setMainProcess(loop)
		val actuatorPort = DefaultNetworkActuatorPort(env = context)

		val target =
			if (switchConf(context, "vA") == RailSwitch.Conf.MAIN) RailSwitch.Conf.BRANCH else RailSwitch.Conf.MAIN
		loop.controlStepListener =
			ControlStepListener {
				applyDecision(DispatchDecision.SetSwitchPosition("vA", target), loop, context, actuatorPort)
			}
		context.run()

		assertThat(switchConf(context, "vA")).isEqualTo(target)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `SetSwitchPosition on an unknown switch does not throw`() {
		val context = loadVyhybnaContext()
		context.getInOuts()
		val loop = ShuntingLoop(context, endTime = 0L)
		context.setMainProcess(loop)
		val actuatorPort = DefaultNetworkActuatorPort(env = context)

		loop.controlStepListener =
			ControlStepListener {
				applyDecision(
					DispatchDecision.SetSwitchPosition("doesNotExist", RailSwitch.Conf.BRANCH),
					loop,
					context,
					actuatorPort
				)
			}
		context.run()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `ReleaseRoute for a train holding no reservation is a no-op`() {
		val context = loadVyhybnaContext()
		context.getInOuts()
		val loop = ShuntingLoop(context, endTime = 0L)
		context.setMainProcess(loop)
		val actuatorPort = DefaultNetworkActuatorPort(env = context)

		loop.controlStepListener =
			ControlStepListener {
				applyDecision(DispatchDecision.ReleaseRoute("ghostTrain"), loop, context, actuatorPort)
			}
		context.run()
	}

	/**
	 * Runs [actions] once, in the first control step that sees two queued trains, with their names.
	 * Since Issue #1459 the port reserves only for a train the main process knows (approved or
	 * queued), so these tests ask for routes of real queued trains, not of invented names. No
	 * dispatcher is wired, so the generated trains stay queued.
	 *
	 * @return the two train names the actions ran with, or `null` if no step saw two queued trains
	 */
	private fun withTwoQueuedTrains(
		loop: ShuntingLoop,
		actions: (first: String, second: String) -> Unit
	): () -> Pair<String, String>? {
		var used: Pair<String, String>? = null
		loop.controlStepListener =
			ControlStepListener {
				val queued = loop.getQueuedTrains()
				if (used == null && queued.size >= 2) {
					val pair = queued[0].trainId to queued[1].trainId
					used = pair
					actions(pair.first, pair.second)
				}
			}
		return { used }
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `RequestRoute reserves a path, and a competing request logs a conflict without throwing`() {
		val context = loadVyhybnaContext()
		context.getInOuts()
		val loop = ShuntingLoop(context, endTime = QUEUEING_END_TIME)
		context.setMainProcess(loop)
		val actuatorPort = DefaultNetworkActuatorPort(env = context)

		val released = AtomicBoolean(false)
		val trains =
			withTwoQueuedTrains(loop) { first, second ->
				applyDecision(DispatchDecision.RequestRoute(first, "A", "zA"), loop, context, actuatorPort)
				// The second train competes for the same route while the first still holds it ->
				// the Conflict branch must be logged, not thrown.
				applyDecision(DispatchDecision.RequestRoute(second, "A", "zA"), loop, context, actuatorPort)
				released.set(actuatorPort.releaseRoute(first))
			}
		context.run()

		assertThat(trains(), "two queued trains were seen").isNotNull()
		// releaseRoute only returns true if the first train's RequestRoute actually reserved
		// something — this is the observable proof that the Reserved branch was applied.
		assertThat(released.get()).isTrue()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `RequestRoute announces its grant and its refusal for the run-end accounting, loop counters unchanged`() {
		val context = loadVyhybnaContext()
		context.getInOuts()
		val loop = ShuntingLoop(context, endTime = QUEUEING_END_TIME)
		context.setMainProcess(loop)
		val actuatorPort = DefaultNetworkActuatorPort(env = context)
		val events = mutableListOf<RunAccountingEvent>()
		context.onRunAccountingEvent { events.add(it) }

		val trains =
			withTwoQueuedTrains(loop) { first, second ->
				applyDecision(DispatchDecision.RequestRoute(first, "A", "zA"), loop, context, actuatorPort)
				applyDecision(DispatchDecision.RequestRoute(second, "A", "zA"), loop, context, actuatorPort)
				actuatorPort.releaseRoute(first)
			}
		context.run()

		val (first, second) = requireNotNull(trains()) { "no control step saw two queued trains" }
		assertThat(events.filterIsInstance<RunAccountingEvent.RouteGranted>().map { it.trainId }.toSet())
			.isEqualTo(setOf(first))
		assertThat(events.filterIsInstance<RunAccountingEvent.ReservationRefused>().map { it.trainId }.toSet())
			.isEqualTo(setOf(second))
		// Documented legacy behaviour: RequestRoute never moved the loop counters.
		assertThat(loop.getBlockTransitions(first)).isEqualTo(0)
		assertThat(loop.getFailedReservations()).isEqualTo(0)
	}

	/**
	 * Issue #1459 (ADR part 1b O2, owner ruling O6): a route request for a train the main process
	 * does not know is refused with [cz.vutbr.fit.interlockSim.ports.RouteRequestResult.UnknownTrain]
	 * and reserves nothing, so no route can get a phantom owner. Before, the invented name got the
	 * route. The refusal is a result, so `applyDecision` counts it like any other refused request.
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `RequestRoute for an unknown train reserves nothing and is counted as UNKNOWN_TRAIN`() {
		val context = loadVyhybnaContext()
		context.getInOuts()
		val loop = ShuntingLoop(context, endTime = 0L)
		context.setMainProcess(loop)
		val actuatorPort = DefaultNetworkActuatorPort(env = context)
		val events = mutableListOf<RunAccountingEvent>()
		context.onRunAccountingEvent { events.add(it) }

		val released = AtomicBoolean(true)
		loop.controlStepListener =
			ControlStepListener {
				applyDecision(DispatchDecision.RequestRoute("phantom", "A", "zA"), loop, context, actuatorPort)
				released.set(actuatorPort.releaseRoute("phantom"))
			}
		context.run()

		assertThat(released.get(), "the unknown train holds nothing to release").isFalse()
		assertThat(events.filterIsInstance<RunAccountingEvent.RouteGranted>()).isEmpty()
		assertThat(events.filterIsInstance<RunAccountingEvent.ReservationRefused>().map { it.trainId to it.kind })
			.isEqualTo(listOf("phantom" to FailedReservationKind.UNKNOWN_TRAIN))
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `a low-level hold of an unknown train is refused in the synchronous path and does not throw`() {
		// Issue #1483: the decision HoldTrain is gone; its timed form is the low-level Hold(train, AtSimTime).
		// The synchronous wiring now carries a train-lifecycle port, which refuses a hold of a train it does not
		// know at commit (DROPPED_INVALID) instead of the old warn-and-drop; nothing throws.
		val context = loadVyhybnaContext()
		context.getInOuts()
		val loop = ShuntingLoop(context, endTime = 0L)
		context.setMainProcess(loop)
		val actuatorPort = DefaultNetworkActuatorPort(env = context)
		val lifecycle = DefaultTrainLifecyclePort(context, loop, actuator = actuatorPort, routeTable = { RouteTable.EMPTY })
		val executor = NetworkCommandExecutor(actuatorPort, loop::approveQueuedTrain, lifecycle)
		val results = mutableListOf<CommitResult>()

		loop.controlStepListener =
			ControlStepListener {
				val hold = LowLevelCommand.Hold("ghostTrain", HoldRelease.AtSimTime(30.0), ActionAuthor.RULE_BASED, 0L)
				val result = executor.execute(hold, 1L, 1L)
				results += result
				loop.applyInlineCommit(CommandCommit(1L, 1L, 1L, 1L, hold, result))
			}
		context.run() // must complete without throwing

		assertThat((results.single() as CommitResult.Refused).denial.code).isEqualTo(DenialCode.DROPPED_INVALID)
		assertThat(lifecycle.isHeld("ghostTrain")).isFalse()
	}

	private companion object {
		/** Long enough for the generator to queue at least two trains on vyhybna (no dispatcher admits them). */
		const val QUEUEING_END_TIME = 300L
	}
}
