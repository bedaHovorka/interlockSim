/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.context.ContextCreationException
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.context.ThrottlingSimulationController
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.dispatcher.AgentDriverLoop
import cz.vutbr.fit.interlockSim.dispatcher.AgentDriverLoopHolder
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CorrelationCycleCounter
import cz.vutbr.fit.interlockSim.dispatcher.DecisionChannel
import cz.vutbr.fit.interlockSim.dispatcher.DefaultSnapshotSignal
import cz.vutbr.fit.interlockSim.dispatcher.DelegatingSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.IdleWorkWatchdogStep
import cz.vutbr.fit.interlockSim.dispatcher.ModelProfileHolder
import cz.vutbr.fit.interlockSim.dispatcher.NoDecisionChannel
import cz.vutbr.fit.interlockSim.dispatcher.OrphanReservationSweeper
import cz.vutbr.fit.interlockSim.dispatcher.PacingSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.RegistryPartialRouteReleaser
import cz.vutbr.fit.interlockSim.dispatcher.SettledPictureGate
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.StationCapacity
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.observation.DispatcherObservationProjector
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeAggregator
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.planner.CompositeActionOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.LastRefusalBoard
import cz.vutbr.fit.interlockSim.dispatcher.planner.LlmCircuitBreaker
import cz.vutbr.fit.interlockSim.dispatcher.planner.MeasuringPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.PlannerCapabilities
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.dispatcher.planner.assertPlannerPacingCompatible
import cz.vutbr.fit.interlockSim.dispatcher.publish
import cz.vutbr.fit.interlockSim.dispatcher.routing.CommandStreamCapture
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedReplayFeeder
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.dispatcher.routing.closeRunsAtRunEnd
import cz.vutbr.fit.interlockSim.dispatcher.runRecordProvider
import cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyEvent
import cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyEventType
import cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyListener
import cz.vutbr.fit.interlockSim.ports.DefaultDispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.TrainPlan
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.DispatchDecisionListenerHub
import cz.vutbr.fit.interlockSim.sim.Dispatcher
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.sim.Generator
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.sim.MultiTrainLoop
import cz.vutbr.fit.interlockSim.sim.PlannedArrivals
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.ThreeTrainLoop
import cz.vutbr.fit.interlockSim.sim.collision.DefaultCollisionDetectionService
import cz.vutbr.fit.interlockSim.sim.metrics.wireConflictOverlapCount
import cz.vutbr.fit.interlockSim.sim.onRunEnded
import cz.vutbr.fit.interlockSim.sim.wireSynchronousDispatcher
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.timetable.TrafficIdentity
import cz.vutbr.fit.interlockSim.util.Resources
import cz.vutbr.fit.interlockSim.util.Util
import org.koin.core.parameter.parametersOf
import org.koin.core.scope.Scope
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Semaphore

/**
 * Registry of available simulation examples.
 *
 * This class manages the registration and creation of built-in simulation examples.
 * It replaces the legacy reflection-based @Example annotation system with a type-safe
 * map registry approach.
 *
 * Example factory functions take a SimulationContextFactory and command line arguments,
 * and return a configured SimulationContext ready to run.
 *
 * **Example Types:**
 * - **console examples**: Run simulation in console mode with text output (no GUI)
 * - **guiExamples**: Run simulation with animated GUI visualization
 *
 * @since January 2026 (refactored from reflection-based system)
 */
class ExampleRegistry {
	companion object {
		internal const val END_TIME_NOT_SPECIFIED = "End time of simulation not specified"

		/**
		 * Praha low traffic (Goal 1B SP10.2, Issue #1366; traffic-simulation-expert ruling): at most
		 * this many trains admitted at once, of the Station variant's capacity 9.
		 */
		internal const val PRAHA_MAX_CONCURRENT_TRAINS = 4

		/** Praha low traffic: the generator stops after this many trains (Issue #1366 ruling). */
		internal const val PRAHA_MAX_TRAINS = 8
	}

	/**
	 * The arrival settings a shunting-loop example hands to its [ShuntingLoop]; [DEFAULT] keeps the
	 * loop's own defaults (topology capacity, historical seed 0, unlimited trains, every
	 * opposite-side endpoint pair). [switchLegalPairsOnly] restricts the generated pairs to those
	 * with a switch-legal route ([ShuntingLoop.switchLegalPairsOnly], Issue #1376). [plannedArrivals] replaces the
	 * random generator with a timetable (Issue #1590), whose [longestPlannedDwellSeconds] enters the idle bound.
	 * [trainPlan] is the static plan of that timetable (Issue #1644), installed at wiring ([installTrainPlan]).
	 */
	internal data class LoopTraffic(
		val maxConcurrentTrains: Int?,
		val seed: Long,
		val maxTrains: Int?,
		val switchLegalPairsOnly: Boolean = false,
		val plannedArrivals: PlannedArrivals? = null,
		val longestPlannedDwellSeconds: Double = 0.0,
		val trainPlan: TrainPlan = TrainPlan.EMPTY,
		/**
		 * The traffic identity of a timetable traffic (Issue #1641): its revision, level and disturbance range; `null`
		 * for generator traffic, whose [identity] follows [seed].
		 */
		val identityOverride: TrafficIdentity? = null,
		/** The train length of the traffic (Issue #1640), for the capacity per through route; generator trains are 40 m. */
		val trainLengthMetres: Double = Generator.TRAIN_LENGTH_METRES
	) {
		/**
		 * The traffic identity the run JSON records (Issue #1641): [identityOverride], else generator traffic of [seed]
		 * (derived, so a `copy(seed = …)` records its own seed). Published by [installTrainPlan].
		 */
		val identity: TrafficIdentity get() = identityOverride ?: TrafficIdentity.generator(seed)

		/**
		 * The seed of the loop's random generator: [seed], except with [plannedArrivals] (Issue #1590), where the
		 * generator does not run and [seed] is the traffic seed of the arrival disturbance.
		 */
		val generatorSeed: Long get() = if (plannedArrivals == null) seed else 0L

		companion object {
			val DEFAULT = LoopTraffic(maxConcurrentTrains = null, seed = 0L, maxTrains = null)
		}
	}

	/**
	 * The traffic of both Praha arms (Issue #1366). "Low traffic" means: at most
	 * [PRAHA_MAX_CONCURRENT_TRAINS] concurrent of capacity 9, [PRAHA_MAX_TRAINS] trains, 43 s mean
	 * exponential arrivals (the `Generator` default). Reason: SP10 low traffic; high traffic is
	 * Goal 9B, and so is any arrival-process parameter (mean gap, minimum gaps).
	 *
	 * The generator seed is the optional `args[3]` (default 0, the historical seed). It depends on
	 * nothing else, so run i of the LLM arm and run i of the rule-based arm, given the same seed,
	 * get the same arrival stream (paired runs).
	 *
	 * Both arms draw only endpoint pairs with a switch-legal route (Issue #1376): some cross-side
	 * pairs of the Station variant have none, and a train generated for one could never reach its
	 * destination, which would confound the arm comparison.
	 */
	internal fun prahaTraffic(args: Array<String>): LoopTraffic =
		LoopTraffic(
			maxConcurrentTrains = PRAHA_MAX_CONCURRENT_TRAINS,
			seed = args.getOrNull(3)?.toLong() ?: 0L,
			maxTrains = PRAHA_MAX_TRAINS,
			switchLegalPairsOnly = true
		)

	/**
	 * Reads and parses the mandatory end-time argument (`args[2]`) shared by the
	 * shunting-loop example factories.
	 *
	 * @throws ContextCreationException if the argument is missing (fewer than 3 CLI arguments)
	 */
	private fun requireEndTimeArg(args: Array<String>): Long {
		if (args.size < 3) {
			throw ContextCreationException(END_TIME_NOT_SPECIFIED)
		}
		return args[2].toLong()
	}

	/**
	 * Reads an example network XML from the classpath.
	 *
	 * Internal for direct testing of the found/missing resource paths.
	 *
	 * @param path Classpath location of the XML resource
	 * @return Content of the resource
	 * @throws ContextCreationException if the resource is missing from the classpath
	 */
	internal fun readExampleXml(path: String = BuiltinNetworks.VYHYBNA_XML_PATH): String =
		try {
			Resources.read(path)
		} catch (e: IllegalArgumentException) {
			throw ContextCreationException("Example resource not found on classpath: $path", e)
		}

	/**
	 * Creates a [DefaultSimulationContext] from the built-in network XML and hands it
	 * to [block] for example-specific wiring.
	 *
	 * This is the one shared path for every example factory: read the XML, parse it with
	 * [factory], and initialize the dynamic wrapper map by calling `getInOuts()` — a
	 * step every example needs before it can build its simulation process.
	 *
	 * @param factory The simulation context factory to parse the XML with
	 * @param xmlPath Classpath location of the network XML; vyhybna by default
	 * @param block Wiring applied to the fresh context; its receiver is the context
	 * @return The wired context, ready to run
	 * @throws ContextCreationException if the resource or the XML is invalid
	 */
	private inline fun withExampleContext(
		factory: SimulationContextFactory,
		xmlPath: String = BuiltinNetworks.VYHYBNA_XML_PATH,
		block: DefaultSimulationContext.() -> Unit
	): SimulationContext =
		readExampleXml(xmlPath)
			.byteInputStream()
			.use { stream ->
				val context = Util.assertInstanceOf<DefaultSimulationContext>(factory.createContext(stream))
				// Initialize dynamic wrapper map by calling getInOuts()
				context.getInOuts()
				context.apply(block)
				// Issue #1616: every example records the R40 count, also one that wires no dispatcher (multiTrainLoop,
				// threeTrainLoop); a context the block already wired keeps its count.
				wireConflictOverlapCount(context)
				context
			}

	/**
	 * Registry of console-based examples. Maps example name to factory function.
	 *
	 * **shuntingLoopAI** is registered here (in addition to [guiExamples]) since
	 * Issue #873 (SP2c.26 follow-up I2, R8 resolution): [createShuntingLoopAIExample]
	 * wires the async LLM planner to a [ThrottlingSimulationController] instead of
	 * [NoOpSimulationController], so [assertPlannerPacingCompatible] no longer blocks
	 * headless/console AI runs. The guard itself is unchanged — see the Issue #873 KDoc
	 * on [ThrottlingSimulationController] for the full rationale.
	 */
	val examples: Map<String, (SimulationContextFactory, Array<String>) -> SimulationContext> =
		mapOf(
			ExampleNames.SHUNTING_LOOP to ::createShuntingLoopExample,
			ExampleNames.SHUNTING_LOOP_AI to ::createShuntingLoopAIExample,
			ExampleNames.SHUNTING_LOOP_SYNC to ::createShuntingLoopSyncExample,
			ExampleNames.CERVENY_UJEZD to ::createCervenyUjezdExample,
			ExampleNames.CERVENY_UJEZD_AI to ::createCervenyUjezdAIExample,
			ExampleNames.CERVENY_UJEZD_SYNC to ::createCervenyUjezdSyncExample,
			ExampleNames.PRAHA_HLAVNI_NADRAZI to ::createPrahaHlavniNadraziExample,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_AI to ::createPrahaHlavniNadraziAIExample,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK to { f, a -> createPrahaPeakExample(f, a) },
			ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI to { f, a -> createPrahaPeakAIExample(f, a) },
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16 to { f, a -> createPrahaLevel16Example(f, a) },
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI to { f, a -> createPrahaLevel16AIExample(f, a) },
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED to
				{ f, a -> createPrahaLevel16LateBunchedExample(f, a) },
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI to
				{ f, a -> createPrahaLevel16LateBunchedAIExample(f, a) },
			ExampleNames.MULTI_TRAIN_LOOP to ::createMultiTrainLoopExample,
			ExampleNames.THREE_TRAIN_LOOP to ::createThreeTrainLoopExample
		)

	/**
	 * Registry of GUI-based examples. Maps example name to factory function.
	 *
	 * GUI examples create SimulationContext instances that are designed to be displayed
	 * in the animated Frame with AnimationController, EventTimelinePanel, and ControlPanel.
	 */
	val guiExamples: Map<String, (SimulationContextFactory, Array<String>) -> SimulationContext> =
		mapOf(
			ExampleNames.SHUNTING_LOOP to ::createShuntingLoopGuiExample,
			ExampleNames.SHUNTING_LOOP_AI to ::createShuntingLoopAIGuiExample,
			ExampleNames.CERVENY_UJEZD to ::createCervenyUjezdGuiExample,
			ExampleNames.CERVENY_UJEZD_AI to ::createCervenyUjezdAIGuiExample,
			ExampleNames.PRAHA_HLAVNI_NADRAZI to ::createPrahaHlavniNadraziGuiExample,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_AI to ::createPrahaHlavniNadraziAIGuiExample,
			// Issues #1590, #1643, #1642: the LLM arms of the peak, the 16-train level and its late-and-bunched range
			// stay out of the GUI before the #1593 sign-off (R51, owner point O2).
			ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK to { f, a -> createPrahaPeakGuiExample(f, a) },
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16 to { f, a -> createPrahaLevel16GuiExample(f, a) },
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED to
				{ f, a -> createPrahaLevel16LateBunchedGuiExample(f, a) },
			ExampleNames.MULTI_TRAIN_LOOP to ::createMultiTrainLoopGuiExample,
			ExampleNames.THREE_TRAIN_LOOP to ::createThreeTrainLoopGuiExample
		)

	/**
	 * Names of the examples whose dispatching decisions come from the LLM arm.
	 *
	 * The registry owns this fact because it is the registry that wires the LLM planner.
	 * Callers must not re-derive it from the name (Issue #839).
	 */
	private val llmExamples: Set<String> =
		setOf(
			ExampleNames.SHUNTING_LOOP_AI,
			ExampleNames.CERVENY_UJEZD_AI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_AI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI
		)

	/**
	 * Returns `true` if the example named [name] is driven by the LLM dispatcher.
	 *
	 * Used by the GUI launch path to pick the window title (Issue #839).
	 */
	fun usesLlmDispatcher(name: String): Boolean = name in llmExamples

	/**
	 * Returns a sorted list of available console example names.
	 */
	fun getAvailableExamples(): List<String> = examples.keys.sorted()

	/**
	 * Returns a sorted list of available GUI example names.
	 */
	fun getAvailableGuiExamples(): List<String> = guiExamples.keys.sorted()

	/**
	 * Creates a shunting loop simulation example for console mode.
	 *
	 * This example demonstrates a train performing shunting operations on the
	 * shunting loop railway network configuration.
	 *
	 * @param factory The simulation context factory
	 * @param args Command line arguments (expects endTime as args[2])
	 * @return Configured simulation context ready to run
	 * @throws ContextCreationException if configuration fails or endTime is missing
	 */
	private fun createShuntingLoopExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext =
		ruleBasedAgentShuntingLoopExample(factory, args, BuiltinNetworks.VYHYBNA_XML_PATH, loopTrafficOf(args))

	/**
	 * Shared body of the console rule-based examples on the dispatcher-agent stack — the A4 control
	 * arm `shuntingLoop` and its Cerveny Ujezd twin `cervenyUjezd` (Issue #1276); they differ only
	 * in the network XML. Unlike [syncShuntingLoopExample] this wiring declares an
	 * [AgentDriverLoop], so the run writes the per-run JSON an `aiSweep` control arm needs.
	 */
	internal fun ruleBasedAgentShuntingLoopExample(
		factory: SimulationContextFactory,
		args: Array<String>,
		xmlPath: String,
		traffic: LoopTraffic = LoopTraffic.DEFAULT
	): SimulationContext {
		val endTime = requireEndTimeArg(args)
		return withExampleContext(factory, xmlPath) {
			val loop =
				ShuntingLoop(
					this,
					endTime,
					maxConcurrentTrains = traffic.maxConcurrentTrains,
					seed = traffic.generatorSeed,
					maxTrains = traffic.maxTrains,
					switchLegalPairsOnly = traffic.switchLegalPairsOnly,
					plannedArrivals = traffic.plannedArrivals
				)
			installTrainPlan(traffic, loop)
			wireDispatcherAgent(this, loop, NoOpSimulationController, barrierControlStep = true)
			setMainProcess(loop)
		}
	}

	/**
	 * Shared body of the console synchronous shunting-loop examples; they differ only in the
	 * network XML (the same shape the native registry solved with one `createShuntingLoop`).
	 * The named factories below keep their own 2-arg signatures — the tests pin them by
	 * reflection (`ExampleLoadingTest`).
	 */
	private fun syncShuntingLoopExample(
		factory: SimulationContextFactory,
		args: Array<String>,
		xmlPath: String
	): SimulationContext {
		val endTime = requireEndTimeArg(args)
		return withExampleContext(factory, xmlPath) {
			val loop = ShuntingLoop(this, endTime)
			// Issue #1641: the loop runs with ShuntingLoop's default seed, the seed of LoopTraffic.DEFAULT.
			scope.publish(LoopTraffic.DEFAULT.identity)
			loop.installStallDeferral()
			wireSynchronousDispatcher(this, loop)
			setMainProcess(loop)
		}
	}

	/**
	 * Shared body of the GUI shunting-loop examples; they differ only in the network XML.
	 */
	internal fun guiShuntingLoopExample(
		factory: SimulationContextFactory,
		args: Array<String>,
		xmlPath: String,
		traffic: LoopTraffic = LoopTraffic.DEFAULT
	): SimulationContext {
		val endTime = requireEndTimeArg(args)
		return withExampleContext(factory, xmlPath) { wireGuiLoop(this, endTime, traffic) }
	}

	/**
	 * Wires [context] as an animated GUI run: a [ShuntingLoop] with [traffic] and its rule-based dispatcher. Shared by
	 * the GUI examples and a layout from a file ([FileRunWiring], Issue #1955).
	 */
	internal fun wireGuiLoop(
		context: DefaultSimulationContext,
		endTime: Long,
		traffic: LoopTraffic
	) {
		// Enable real-time synchronization for GUI mode with 1x speed multiplier
		val loop =
			ShuntingLoop(
				context,
				endTime,
				enableRealTimeSync = true,
				initialSpeedMultiplier = 1.0,
				maxConcurrentTrains = traffic.maxConcurrentTrains,
				seed = traffic.generatorSeed,
				maxTrains = traffic.maxTrains,
				switchLegalPairsOnly = traffic.switchLegalPairsOnly,
				plannedArrivals = traffic.plannedArrivals
			)
		context.installTrainPlan(traffic, loop)
		// SP4.2 (Issue #564): pace the agent loop with the GUI's real-time sync.
		// The scoped DelegatingSimulationController is handed to the driver here;
		// gui.SimulationController attaches the live SimulationRunner as its
		// delegate when the run starts (and detaches it on stop).
		wireDispatcherAgent(context, loop, context.scope.get<DelegatingSimulationController>())
		context.setMainProcess(loop)
	}

	/**
	 * Creates a shunting loop example wired with the plain [wireSynchronousDispatcher],
	 * mirroring the native `fast-sim` CLI's `shuntingLoop` construction exactly.
	 *
	 * The default console `shuntingLoop` example runs the Goal 10 dispatcher-agent stack
	 * ([wireDispatcherAgent], Issue #733), which does not exist on the native target —
	 * so its output can never match `fast-sim.kexe` count-for-count. This `sync` variant
	 * exists for cross-platform determinism validation: the CI compare-outputs job and
	 * [cz.vutbr.fit.interlockSim.sim.CrossPlatformParityTest] compare its output against
	 * the native binary's and require **exact** equality (kDisco RNG is bit-identical
	 * across platforms since bedaHovorka/kdisco#69 was fixed).
	 *
	 * @param factory The simulation context factory
	 * @param args Command line arguments (expects endTime as args[2])
	 * @return Configured simulation context ready to run
	 * @throws ContextCreationException if configuration fails or endTime is missing
	 */
	private fun createShuntingLoopSyncExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext = syncShuntingLoopExample(factory, args, BuiltinNetworks.VYHYBNA_XML_PATH)

	/**
	 * Creates the Cerveny Ujezd station example for console mode (Goal 1B SP3.2, Issue #1164).
	 *
	 * Since Issue #1276 (SP10.1, PR #1282 review) this is the station's rule-based **control arm**
	 * on the dispatcher-agent `aiSweep` grid: the [createShuntingLoopExample] wiring on
	 * `cerveny_ujezd.xml` — dispatcher-agent stack, rule-based planner, [NoOpSimulationController],
	 * per-tick barrier — so the run writes the per-run JSON the grid needs. It keeps exactly the
	 * `shuntingLoop` to `shuntingLoopAI` shape; the recorder binding is the Koin-bound RULE_BASED
	 * arm, so no example-level override is needed.
	 *
	 * The synchronous, native-parity build stays reachable as [createCervenyUjezdSyncExample] on the
	 * JVM and as the native `fast-sim` CLI's `cervenyUjezd`.
	 *
	 * @param factory The simulation context factory
	 * @param args Command line arguments (expects endTime as args[2])
	 * @return Configured simulation context ready to run
	 * @throws ContextCreationException if configuration fails or endTime is missing
	 */
	private fun createCervenyUjezdExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext =
		ruleBasedAgentShuntingLoopExample(factory, args, BuiltinNetworks.CERVENY_UJEZD_XML_PATH, loopTrafficOf(args))

	/**
	 * Creates the synchronous parity twin of [createCervenyUjezdExample] (Issue #1276, PR #1282
	 * review): the [createShuntingLoopSyncExample] wiring on `cerveny_ujezd.xml`, exactly what the
	 * native `fast-sim` CLI's `cervenyUjezd` builds. The console `cervenyUjezd` example runs the
	 * dispatcher-agent stack (Issue #1276), whose wiring does not exist on the native target, so
	 * `CrossPlatformParityTest` compares this twin's JVM output against the native run —
	 * `shuntingLoopSync` plays the same role on vyhybna.
	 *
	 * @param factory The simulation context factory
	 * @param args Command line arguments (expects endTime as args[2])
	 * @return Configured simulation context ready to run
	 * @throws ContextCreationException if configuration fails or endTime is missing
	 */
	private fun createCervenyUjezdSyncExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext = syncShuntingLoopExample(factory, args, BuiltinNetworks.CERVENY_UJEZD_XML_PATH)

	/**
	 * Creates the Cerveny Ujezd station example for the animated GUI (Issue #1164): the rule-based
	 * dispatcher-agent stack on `cerveny_ujezd.xml` with real-time synchronization, paced by the
	 * GUI like [createShuntingLoopGuiExample].
	 *
	 * @param factory The simulation context factory
	 * @param args Command line arguments (expects endTime as args[2])
	 * @return Configured simulation context ready to run in GUI
	 * @throws ContextCreationException if configuration fails or endTime is missing
	 */
	private fun createCervenyUjezdGuiExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext =
		guiShuntingLoopExample(factory, args, BuiltinNetworks.CERVENY_UJEZD_XML_PATH, loopTrafficOf(args))

	/**
	 * Creates the Cerveny Ujezd station example with the LLM dispatcher for console mode
	 * (Goal 1B SP10.1, Issue #1276): the [createShuntingLoopAIExample] wiring on `cerveny_ujezd.xml`.
	 *
	 * The prompts and tools are the shipped vyhybna-shaped ones, and the planner's rule-based
	 * fallback keeps the vyhybna admission cap; SP10.1 measures that baseline before SP8 (#1155)
	 * changes either.
	 *
	 * @param factory The simulation context factory
	 * @param args Command line arguments (expects endTime as args[2])
	 * @return Configured simulation context ready to run in console mode
	 * @throws ContextCreationException if configuration fails or endTime is missing
	 */
	private fun createCervenyUjezdAIExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext =
		llmShuntingLoopExample(factory, args, BuiltinNetworks.CERVENY_UJEZD_XML_PATH, loopTrafficOf(args))

	/**
	 * Creates the Cerveny Ujezd station example with the LLM dispatcher for the animated GUI
	 * (Issue #1276): the [createShuntingLoopAIGuiExample] wiring on `cerveny_ujezd.xml`.
	 *
	 * @param factory The simulation context factory
	 * @param args Command line arguments (expects endTime as args[2])
	 * @return Configured simulation context ready to run in GUI
	 * @throws ContextCreationException if configuration fails or endTime is missing
	 */
	private fun createCervenyUjezdAIGuiExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext =
		llmGuiShuntingLoopExample(factory, args, BuiltinNetworks.CERVENY_UJEZD_XML_PATH, loopTrafficOf(args))

	/**
	 * Creates the Praha hlavni nadrazi rule-based control arm for console mode (Goal 1B SP10.2,
	 * Issue #1366): the [createCervenyUjezdExample] wiring on the Praha Station variant
	 * (`praha-hlavni-nadrazi-station.xml`), with the low traffic of [prahaTraffic].
	 *
	 * @param factory The simulation context factory
	 * @param args Command line arguments (endTime as args[2], optional generator seed as args[3])
	 * @return Configured simulation context ready to run
	 * @throws ContextCreationException if configuration fails or endTime is missing
	 */
	private fun createPrahaHlavniNadraziExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext =
		ruleBasedAgentShuntingLoopExample(
			factory,
			args,
			BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
			prahaTraffic(args)
		)

	/**
	 * Creates the Praha hlavni nadrazi LLM arm for console mode (Issue #1366): the
	 * [createCervenyUjezdAIExample] wiring on the Praha Station variant, with the same traffic as
	 * its control twin [createPrahaHlavniNadraziExample] ([prahaTraffic]).
	 *
	 * @param factory The simulation context factory
	 * @param args Command line arguments (endTime as args[2], optional generator seed as args[3])
	 * @return Configured simulation context ready to run in console mode
	 * @throws ContextCreationException if configuration fails or endTime is missing
	 */
	private fun createPrahaHlavniNadraziAIExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext =
		llmShuntingLoopExample(factory, args, BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH, prahaTraffic(args))

	/**
	 * Creates the Praha hlavni nadrazi rule-based arm for the animated GUI (Issue #1366), with the
	 * low traffic of [prahaTraffic].
	 *
	 * @param factory The simulation context factory
	 * @param args Command line arguments (endTime as args[2], optional generator seed as args[3])
	 * @return Configured simulation context ready to run in GUI
	 * @throws ContextCreationException if configuration fails or endTime is missing
	 */
	private fun createPrahaHlavniNadraziGuiExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext =
		guiShuntingLoopExample(factory, args, BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH, prahaTraffic(args))

	/**
	 * Creates the Praha hlavni nadrazi LLM arm for the animated GUI (Issue #1366), with the low
	 * traffic of [prahaTraffic].
	 *
	 * @param factory The simulation context factory
	 * @param args Command line arguments (endTime as args[2], optional generator seed as args[3])
	 * @return Configured simulation context ready to run in GUI
	 * @throws ContextCreationException if configuration fails or endTime is missing
	 */
	private fun createPrahaHlavniNadraziAIGuiExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext =
		llmGuiShuntingLoopExample(factory, args, BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH, prahaTraffic(args))

	/**
	 * Builds the [RunParameters] recorded for an LLM-arm run from the settings that run actually
	 * uses (Issue #847 round 4, R4-5; completed in SP2c.24).
	 *
	 * Round 4 recorded `tickPeriodMs`, `historyN` and `maxActionsPerTick` as
	 * [PARAM_NOT_APPLICABLE] because nothing in production honoured them — they were
	 * settings of the test-only Goal 10 reference loop (removed by Issue #1620) and of `ActionValidator`,
	 * neither ever constructed outside tests. SP2c.24 made all three live on the `AgentLoopDriver` path
	 * (a wall-clock cycle floor, a [cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory],
	 * and a [cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder] cap respectively), so they
	 * are now recorded as what the run was given.
	 *
	 * `seed` stays `null`, and that is not an oversight: Koog 1.5.0 has no path from
	 * [OllamaExecutorConfig] to Ollama's `seed` option, so pinning one is impossible here and
	 * recording a value would claim a reproducibility guarantee the run does not have.
	 *
	 * The model-dependent values come from the run's declared model [profile] (Issue #1587), the
	 * same object that feeds the executor, the planner and the agent factory: `model` is the derived
	 * tag the requests named, and `temperature`, `maxActionsPerTick`, the breaker knobs and
	 * `inferenceTimeoutSeconds` are the effective values (`-D` flags already applied). `tickPeriodMs`
	 * and `historyN` stay values of [runConfig].
	 *
	 * `seed` is the run's sampling seed ([DispatcherRunConfig.samplingSeed]) on a `JSON_PLAN` profile, the one mode
	 * that sends it (Issue #1632), and `null` on the tool-calling mode, which cannot.
	 *
	 * `inferenceTimeoutSeconds` records what the run actually got (Issue #834,
	 * SP2c.11) — the same value threaded into [KoogAgentPlanAdapter]'s `inferenceTimeout` at both
	 * call sites below, so the JSON matches what the run was really bounded by. `promptVariant`
	 * records the name of the [cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant] this run's
	 * [cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory] was built with (#834, SP2c.11),
	 * read from the same profile that supplied it to the factory — so a run JSON names
	 * the prompt that actually produced it, and [RunParameters.DEFAULT_PROMPT_VARIANT]'s
	 * "untracked" sentinel is now reached only when decoding a JSON written before this field
	 * existed. The `.name` (rather than the enum) keeps [RunParameters] decoupled from this enum,
	 * exactly as that field's KDoc requires.
	 *
	 * The circuit-breaker knobs (`circuitBreakerFailureThreshold`/`circuitBreakerCooldownSeconds`,
	 * Issue #1058) are copied from the same profile that builds this run's
	 * [cz.vutbr.fit.interlockSim.dispatcher.planner.LlmCircuitBreaker] — so the run JSON records
	 * the breaker the run actually ran with, keeping a report able to tell a 2-failure breaker
	 * apart from an 8-failure one.
	 *
	 * `internal` rather than `private` so tests can call it directly with a plain (non-Koin)
	 * [DispatcherModelProfile]/[DispatcherRunConfig] pair — the same testability reasoning as
	 * `ruleBasedRunParameters` in `DispatcherAgentModule`.
	 */
	internal fun llmRunParameters(
		profile: DispatcherModelProfile,
		runConfig: DispatcherRunConfig
	): RunParameters =
		RunParameters(
			tickPeriodMs = runConfig.tickPeriodMs,
			historyN = runConfig.historyN,
			temperature = profile.temperature.toDouble(),
			maxActionsPerTick = profile.maxActionsPerTick,
			model = profile.derivedTag,
			seed = runConfig.samplingSeed.takeIf { profile.toolMode == ToolMode.JSON_PLAN },
			inferenceTimeoutSeconds = profile.inferenceTimeoutSeconds,
			promptVariant = profile.promptVariant.name,
			circuitBreakerFailureThreshold = profile.circuitBreakerFailureThreshold,
			circuitBreakerCooldownSeconds = profile.circuitBreakerCooldownSeconds
		)

	/**
	 * Overrides the Koin-scoped [DispatcherRunRecorder] (bound `DispatcherAgentModule`-wide with
	 * arm = RULE_BASED / empty model) with the LLM_TOOL_CALLING arm and the run's actual
	 * [RunParameters], so the per-run JSON identifies its own arm, and with the model profile read from
	 * [ModelfileHashSource] at run start (Issue #1342). Used by both shared helpers,
	 * [llmShuntingLoopExample] (console) and [llmGuiShuntingLoopExample] (GUI).
	 * Issue #847 round 4 (R4-5) / #928.
	 *
	 * **The read does not block construction (Issue #1531).** This starts the run's one read in
	 * the context's [ModelProfileHolder] on its own daemon thread and returns at once; the recorder
	 * reads the profile through `ModelProfileHolder::awaitBlocking` when it builds a snapshot, and
	 * [wireDispatcherAgent] makes the driver loop await it before its first cycle — so the read is
	 * complete before the first LLM cycle and every snapshot carries it, while an unreachable Ollama
	 * no longer holds the thread that builds the example (on the GUI path, the one that opens the run
	 * window). A failed or over-bound read is recorded as absent; nothing is cached by tag name,
	 * since that would pool two runs on the same tag but a rebuilt Modelfile — the exact
	 * misconfiguration the record exists to expose.
	 *
	 * Two waits remain, both bounded by [ModelProfileHolder.DEFAULT_AWAIT_BOUND] (10 s) and felt
	 * only while Ollama hangs: the driver waits before cycle 1 while the headless simulation clock
	 * advances without dispatcher decisions, and the recorder's `finish()` waits for the read — on
	 * the Swing event dispatch thread when a GUI LLM run is stopped within that time. The read must
	 * start here, before the context starts its main process (see [ModelProfileHolder]).
	 */
	private fun declareLlmToolCallingRecorder(
		scope: Scope,
		circuitBreaker: LlmCircuitBreaker
	) {
		val modelProfile = scope.get<ModelProfileHolder>()
		modelProfile.start(scope.get<OllamaExecutorConfig>().modelName, scope.get<ModelfileHashSource>())
		// Issue #1587: the declared profile, published so the GUI dock names the model from the run's start.
		val declared = scope.get<DispatcherModelProfile>().also { scope.publish(it) }
		scope.declare<DispatcherRunRecorder>(
			DefaultDispatcherRunRecorder(
				// Issue #847 (SP2c.24): the sweep driver assigns a deterministic run id per grid
				// cell and passes it in, so an interrupted sweep can tell from the file names
				// which cells already have a result and resume instead of restarting.
				runId = scope.get<DispatcherRunConfig>().runId ?: UUID.randomUUID().toString(),
				arm = DispatcherArm.LLM_TOOL_CALLING,
				params = llmRunParameters(declared, scope.get<DispatcherRunConfig>()),
				circuitBreaker = circuitBreaker,
				// Issue #1342: which Modelfile (and num_predict cap) the run's tag resolves to, read
				// once per run, started above (Issue #1531). A failed read records it absent. Issue #1587: joined with
				// the declared profile; a mismatch gives one WARN.
				modelProfileProvider = declared.runRecordProvider(modelProfile::awaitBlocking)
			)
		)
	}

	/**
	 * Creates a headless shunting loop AI simulation example for console mode (Issue #873).
	 *
	 * Identical to [createShuntingLoopAIGuiExample] in planner construction but wires the
	 * async [KoogAgentPlanAdapter] to a [ThrottlingSimulationController] capped at
	 * [PlannerCapabilities.AGENT_MAX_SPEED_MULTIPLIER] instead of the GUI's
	 * [DelegatingSimulationController]. This satisfies [assertPlannerPacingCompatible]
	 * without `:desktop-ui` on the classpath.
	 *
	 * **Resolution of R8 (Issue #822):** the guard previously blocked headless AI runs
	 * because [NoOpSimulationController] has no pacing and was rejected up-front.
	 * [ThrottlingSimulationController] is a real pacing controller (wall-clock
	 * throttle via `platformSleep`) that does not require any GUI class.
	 *
	 * **Ollama prerequisite:** the local Ollama service must be reachable at the
	 * configured endpoint (default `http://localhost:11434`). Without Ollama, every
	 * cycle is silent (Issue #1413: no rule fallback), trains wait at STOP, and the run
	 * watchdog's idle-work trigger ends the run.
	 *
	 * @param factory The simulation context factory
	 * @param args Command line arguments (expects endTime as args[2])
	 * @return Configured simulation context ready to run in console mode
	 * @throws ContextCreationException if configuration fails or endTime is missing
	 *
	 * @since Issue #873 (SP2c.26 follow-up I2 — headless pacing controller)
	 */
	private fun createShuntingLoopAIExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext = llmShuntingLoopExample(factory, args, BuiltinNetworks.VYHYBNA_XML_PATH, loopTrafficOf(args))

	/**
	 * Shared body of the console LLM examples (`shuntingLoopAI`, and `cervenyUjezdAI` since
	 * Issue #1276); they differ only in the network XML. See [createShuntingLoopAIExample].
	 */
	internal fun llmShuntingLoopExample(
		factory: SimulationContextFactory,
		args: Array<String>,
		xmlPath: String,
		traffic: LoopTraffic = LoopTraffic.DEFAULT,
		scripted: ScriptedLlmSource? = null
	): SimulationContext {
		val endTime = requireEndTimeArg(args)
		return withExampleContext(factory, xmlPath) {
			// Headless: no real-time sync for the ShuntingLoop itself — the simulation
			// runs at full speed. Pacing only applies to the agent-driver loop below.
			val loop =
				ShuntingLoop(
					this,
					endTime,
					maxConcurrentTrains = traffic.maxConcurrentTrains,
					seed = traffic.generatorSeed,
					maxTrains = traffic.maxTrains,
					switchLegalPairsOnly = traffic.switchLegalPairsOnly,
					plannedArrivals = traffic.plannedArrivals
				)
			installTrainPlan(traffic, loop)
			if (scripted != null) {
				// Issue #1641: the scripted twin of this wiring; no model, no Koog adapter (test seam).
				wireScriptedLlmArm(
					this,
					loop,
					scripted,
					StreamSetup(runningReplayHeaderOf(this, traffic, xmlPath), endTime.toDouble())
				)
				setMainProcess(loop)
				return@withExampleContext
			}
			// Issue #873 (R8 resolution): KoogAgentPlanAdapter is async (isAsynchronous=true);
			// ThrottlingSimulationController provides the required pacing for
			// assertPlannerPacingCompatible without `:desktop-ui`.
			// Capped at AGENT_MAX_SPEED_MULTIPLIER so the agent driver has sufficient wall-clock
			// time to produce decisions before the simulation advances past the relevant state.
			val koogAdapter = createLlmPlanner(this)
			val aiPlanner = MeasuringPlanAdapter(koogAdapter)
			// Register in scope so callers outside this factory can retrieve it after the run
			// ends and log a final summary — see MeasuringPlanAdapter.logFinalSummary().
			scope.publish(aiPlanner)
			// Issue #847 round 4 (R4-5): DispatcherAgentModule binds the recorder with
			// arm = RULE_BASED and model = "" for EVERY context, with a comment saying LLM arms
			// would override it — nothing ever did. Left as-is, every LLM run would be written to
			// dispatcher-runs/rule_based/ under an empty model name, silently merging the two arms
			// whose comparison is the whole point of A4. Override with what this example actually
			// runs, so the per-run JSON identifies its own arm and parameters.
			declareLlmToolCallingRecorder(scope, koogAdapter.circuitBreaker)
			// Issue #1618: the R10 pacing controller paces the simulation thread at the smaller of this throttle's
			// speed (the user's speed of a headless run) and the rate the dispatcher's p95 cycle latency allows.
			val throttle = ThrottlingSimulationController(PlannerCapabilities.AGENT_MAX_SPEED_MULTIPLIER)
			val pacingController = PacingSimulationController(throttle, throttle, wireLlmPacing(scope, koogAdapter))
			wireDispatcherAgent(
				this,
				loop,
				pacingController,
				plannerOverride = PlannerOverride(aiPlanner, tickSource = koogAdapter),
				stream = StreamSetup(runningReplayHeaderOf(this, traffic, xmlPath), endTime.toDouble())
			)
			// Issue #847 cleanup pass: declare under the SimulationController supertype so
			// Main.runExample() can retrieve and pass the SAME instance to context.run().
			// Without this, run() defaults to NoOpSimulationController, and pacingController
			// only ever paces the AgentLoopDriver thread — never the kDisco kernel loop it was
			// built to be paced against. assertPlannerPacingCompatible checks that the
			// controller TYPE can pace; nothing previously checked that the SAME INSTANCE
			// reaches the simulation kernel.
			scope.publish<SimulationController>(pacingController)
			setMainProcess(loop)
		}
	}

	/**
	 * Creates a shunting loop simulation example for GUI mode (Issue #206, #207).
	 *
	 * This example is similar to [createShuntingLoopExample] but designed for display
	 * in the animated Frame with AnimationController, EventTimelinePanel, and ControlPanel.
	 *
	 * **Real-Time Synchronization (Issue #207):**
	 * This GUI example enables real-time synchronization (1x speed) for smooth animation.
	 * The console example runs at maximum speed without synchronization.
	 *
	 * **Threading Model:**
	 * The simulation runs on a background thread (kDisco simulation thread), while the
	 * GUI updates occur on the EDT. AnimationController handles the thread marshaling.
	 *
	 * @param factory The simulation context factory
	 * @param args Command line arguments (expects endTime as args[2])
	 * @return Configured simulation context ready to run in GUI
	 * @throws ContextCreationException if configuration fails or endTime is missing
	 */
	private fun createShuntingLoopGuiExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext = guiShuntingLoopExample(factory, args, BuiltinNetworks.VYHYBNA_XML_PATH, loopTrafficOf(args))

	/**
	 * Creates a shunting loop AI simulation example for GUI mode (SP2b.9, Issue #566).
	 *
	 * Identical to [createShuntingLoopGuiExample] but wires a [KoogAgentPlanAdapter] as the
	 * [DispatcherPlanner] instead of the default [cz.vutbr.fit.interlockSim.dispatcher.planner.RuleBasedPlanAdapter].
	 * The adapter runs the DISPATCHER agent against the configured local Ollama model; a cycle in
	 * which the LLM stalls, answers with nothing or throws is silent (Issue #1413: no rule fallback).
	 *
	 * **Requires pacing:** [KoogAgentPlanAdapter] declares `isAsynchronous = true` (LLM inference
	 * takes real wall-clock time). This GUI version uses [DelegatingSimulationController] for
	 * pause/step/speed-change integration. For headless/console runs, use
	 * [createShuntingLoopAIExample] which uses [ThrottlingSimulationController] instead
	 * (Issue #873, R8 resolution).
	 *
	 * **Ollama prerequisite:** the local Ollama service must be reachable at the configured
	 * endpoint (default `http://localhost:11434`). Without Ollama, every cycle is silent, trains
	 * wait at STOP, and the run watchdog's idle-work trigger ends the run (Issue #1413).
	 *
	 * @param factory The simulation context factory
	 * @param args Command line arguments (expects endTime as args[2])
	 * @return Configured simulation context ready to run in GUI
	 * @throws ContextCreationException if configuration fails or endTime is missing
	 *
	 * @since Issue #566 (SP2b.9 — Goal 10)
	 */
	private fun createShuntingLoopAIGuiExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext = llmGuiShuntingLoopExample(factory, args, BuiltinNetworks.VYHYBNA_XML_PATH, loopTrafficOf(args))

	/**
	 * Shared body of the GUI LLM examples (`shuntingLoopAI`, and `cervenyUjezdAI` since
	 * Issue #1276); they differ only in the network XML. See [createShuntingLoopAIGuiExample].
	 */
	private fun llmGuiShuntingLoopExample(
		factory: SimulationContextFactory,
		args: Array<String>,
		xmlPath: String,
		traffic: LoopTraffic = LoopTraffic.DEFAULT
	): SimulationContext {
		val endTime = requireEndTimeArg(args)
		return withExampleContext(factory, xmlPath) {
			// Enable real-time synchronization for GUI mode with 1x speed multiplier
			val loop =
				ShuntingLoop(
					this,
					endTime,
					enableRealTimeSync = true,
					initialSpeedMultiplier = 1.0,
					maxConcurrentTrains = traffic.maxConcurrentTrains,
					seed = traffic.generatorSeed,
					maxTrains = traffic.maxTrains,
					switchLegalPairsOnly = traffic.switchLegalPairsOnly,
					plannedArrivals = traffic.plannedArrivals
				)
			installTrainPlan(traffic, loop)
			// SP2b.9 (Issue #566): KoogAgentPlanAdapter is async (isAsynchronous=true);
			// DelegatingSimulationController provides the required pacing for
			// assertPlannerPacingCompatible.
			// Issue #817: wrap with MeasuringPlanAdapter to log and measure fallback vs LLM success rate.
			val koogAdapter = createLlmPlanner(this)
			val aiPlanner = MeasuringPlanAdapter(koogAdapter)
			// Register in scope so callers outside this factory (e.g. Frame's
			// SimulationController.STOPPED handler) can retrieve it after the run ends
			// and log a final summary — see MeasuringPlanAdapter.logFinalSummary().
			scope.publish(aiPlanner)
			// Issue #928: DispatcherAgentModule binds the recorder with arm = RULE_BASED and
			// model = "" for EVERY context. createShuntingLoopAIExample (the console variant)
			// overrides this since #847 round 4, but this GUI variant never did — so every GUI
			// shuntingLoopAI run was written to dispatcher-runs/rule_based/ under an empty model
			// name, silently merging the two arms whose comparison is the whole point of A4.
			// Override with what this example actually runs, mirroring createShuntingLoopAIExample.
			declareLlmToolCallingRecorder(scope, koogAdapter.circuitBreaker)
			// Issue #1618: published for the SimulationRunner, which runs the simulation thread on the pacing controller.
			wireLlmPacing(scope, koogAdapter)
			wireDispatcherAgent(
				this,
				loop,
				scope.get<DelegatingSimulationController>(),
				plannerOverride = PlannerOverride(aiPlanner, tickSource = koogAdapter),
				stream = StreamSetup(runningReplayHeaderOf(this, traffic, xmlPath), endTime.toDouble())
			)
			setMainProcess(loop)
		}
	}

	/**
	 * The LLM-backed planner both AI examples build the same way.
	 *
	 * Extracted in the Issue #1058 review round from [createShuntingLoopAIExample] and
	 * [createShuntingLoopAIGuiExample]: the two construction blocks had become byte-identical
	 * copies (the #847/#928 recorder comments at each call site tell how that drift-prone
	 * pattern bit before), so the next copy would have been free to drift alone.
	 *
	 * Every collaborator comes from [DefaultSimulationContext.scope], so
	 * the planner shares the per-context instances (agent factory, command queue, SinkHolder,
	 * CycleHistory) with the Koin-bound tools. The declared model profile (Issue #1587) feeds the
	 * inference timeout and both circuit-breaker knobs, so the
	 * system-property > profile > code-constant precedence applies to all of them alike.
	 *
	 * There is no rule fallback (Issue #1413): the planner gets no [Dispatcher], so the LLM runtime
	 * is free of it by construction.
	 *
	 * Resolves [KoogAgentFactory] eagerly; for REVISED_STRUCTURAL this runs the reservation target
	 * query (Issue #1301) and must stay before `setMainProcess`/`run`.
	 *
	 * @return a fresh [KoogAgentPlanAdapter] with an [LlmCircuitBreaker] (Issue #1058) built from the
	 *   context's configuration
	 */
	private fun createLlmPlanner(context: DefaultSimulationContext): KoogAgentPlanAdapter {
		val scope = context.scope
		val profile = scope.get<DispatcherModelProfile>()
		return KoogAgentPlanAdapter(
			agentFactory = scope.get<KoogAgentFactory>(),
			context = context,
			inferenceTimeout = Duration.ofSeconds(profile.inferenceTimeoutSeconds),
			// Issue #1620: the context's correlation-cycle clock, owned by its DispatcherRuntime.
			correlationCycles = scope.get<CorrelationCycleCounter>(),
			sinkHolder = scope.get<SinkHolder>(),
			// Issue #847 (SP2c.24): the same per-context CycleHistory the agent renders
			// from. Capacity comes from DispatcherRunConfig.historyN; 0 disables it.
			cycleHistory = scope.get<CycleHistory>(),
			// Issue #1058: guards against sustained LLM overload — see KoogAgentPlanAdapter's
			// "Overload handling" KDoc. Threshold/cooldown are values of the model profile (Issue #1587).
			circuitBreaker =
				LlmCircuitBreaker(
					failureThreshold = profile.circuitBreakerFailureThreshold,
					cooldownSeconds = profile.circuitBreakerCooldownSeconds
				),
			// Issue #1639: the emergency queue of the applier built later; a V2 emergency cancel posts there.
			emergencyQueueSource = { armEmergencyQueue(context) }
		)
	}

	/**
	 * The orphan-reservation sweeper of [wireDispatcherAgent] (extracted for the detekt LongMethod budget,
	 * Issue #1480).
	 */
	private fun orphanSweeperOf(
		context: DefaultSimulationContext,
		loop: ShuntingLoop,
		perceptionPort: NetworkPerceptionPort,
		actuatorPort: NetworkActuatorPort
	): OrphanReservationSweeper =
		OrphanReservationSweeper(
			perceptionPort = perceptionPort,
			dispatchLoopSensorPort = DefaultDispatchLoopSensorPort(loop::getLatestObservation),
			actuatorPort = actuatorPort,
			// Issue #847 round 4 (R4-3): reclaim the case round 3 measured most often and could
			// never release — a train stopped ON a block while holding the next one RESERVED and
			// empty ahead of it. releaseRoute cannot do it (its finally drops the occupied block
			// too), so the tail is released block by block from the public reservation API.
			partialReleaser =
				RegistryPartialRouteReleaser(
					registry = context.scope.get<PathReservationRegistry>(),
					pathReservationService = context.getRoutingServices().getPathReservationService()
				),
			// Issue #1484: a held train's holding clock stands still and restarts at the end of the hold.
			expiryClocks = context.getRoutingServices().getExpiryClocks()
		)

	/**
	 * Wires the SP0.11 dispatcher-agent stack onto [loop]:
	 * - resolves the Koin-scoped [NetworkPerceptionPort] and [NetworkActuatorPort] for [context]
	 *   (Goal 10 dispatcher-cannot-approve-trains fix: must be the same instances
	 *   [cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory] injects into its tools —
	 *   constructing separate ones here left the tools' perception port permanently unrefreshed)
	 * - resolves the [DispatcherPlanner] (a factory
	 *   given the loop's [StationCapacity], Issue #1303)
	 *   from [DefaultSimulationContext.scope] via Koin — so swapping the [DispatcherPlanner] binding
	 *   in [dispatcherAgentModule][cz.vutbr.fit.interlockSim.dispatcher.di.dispatcherAgentModule]
	 *   (e.g. to an LLM-backed planner, SP3.6) takes effect here too (Goal 10 seam)
	 * - creates [DispatchDecisionApplier] (with ShuntingLoop counter callbacks, the scoped
	 *   [DispatcherModeState] for applier-mode enforcement, and the scoped
	 *   [SemiAutoRowHolder] for the SEMI_AUTO rows) and registers it as
	 *   [ShuntingLoop.controlStepListener]
	 * - creates [AgentLoopDriver] (with ShuntingLoop observation providers) and registers its
	 *   run-loop on the context's [DispatcherRuntime] (Issue #1585), which the host starts before the run and stops
	 *   after it
	 * - registers [ShuntingLoop.snapshotCaptureHook] to keep the perception-port snapshot fresh
	 *
	 * [controller] is [NoOpSimulationController] for rule-based headless (console) runs,
	 * [ThrottlingSimulationController] for the AI console run ([createShuntingLoopAIExample],
	 * Issue #873 — a real pacing controller so [assertPlannerPacingCompatible] stays effective
	 * for async LLM planners headlessly), and the scoped [DelegatingSimulationController] for
	 * GUI runs (SP4.2, Issue #564):
	 * [gui.SimulationController][cz.vutbr.fit.interlockSim.gui.SimulationController] attaches
	 * the live [SimulationRunner][cz.vutbr.fit.interlockSim.gui.SimulationRunner] as its
	 * delegate when the run starts, so the agent loop is paced by the existing real-time
	 * sync (speed multiplier, pause).
	 *
	 * [plannerOverride] allows callers to supply a specific [DispatcherPlanner] instance
	 * instead of resolving the Koin binding (a [PlannerOverride], since Issue #1641 with its tick source and routed
	 * author).  Pass a [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter] here for the
	 * AI-dispatcher examples (SP2b.9, Issue #566); leave `null` for all rule-based examples
	 * (falls back to the Koin [DispatcherPlanner] factory, given [loop]'s capacity — Issue #1303).
	 *
	 * @since Issue #733 (SP0.11 — Goal 10); SimulationRunner pacing wired in SP4.2 (Issue #564);
	 *   [DispatcherModeState] passed to the applier in Issue #806; the SEMI_AUTO rows replaced its approver in #1619;
	 *   [plannerOverride] added in Issue #566 (SP2b.9)
	 */
	internal fun wireDispatcherAgent(
		context: DefaultSimulationContext,
		loop: ShuntingLoop,
		controller: SimulationController,
		// SP2c.20 follow-up (#843) and Issue #1641: the planner with its tick source and routed author (see
		// PlannerOverride). null for rule-based examples.
		plannerOverride: PlannerOverride? = null,
		// Issue #907: when true, the sim thread blocks on a per-tick semaphore between
		// driverSignal.signal() and applier.onControlStep(), ensuring the driver's decisions for
		// tick N are in the queue before onControlStep() drains it. This closes the OS-scheduler
		// race that made the rule-based arm non-reproducible at 600 s.
		// Must NOT be set for LLM-backed planners: their inference latency (10-25 s) would
		// freeze the sim thread for the duration of each LLM call.
		// Must NOT be set for the GUI rule-based arm either: throttle() runs inside the barrier
		// window, so the sim thread blocks for the full SimulationRunner.throttle() sleep (~2 s in
		// 1x mode), roughly halving GUI animation smoothness. The GUI is interactive and has no
		// reproducibility requirement; #907 targets the 600 s headless measurement runs. Enabled
		// only for the console/headless rule-based arm (NoOpSimulationController call site).
		barrierControlStep: Boolean = false,
		// Issue #1482: the LLM arm's command stream (the replay header of the run) and, for a replay, the recording
		// to re-simulate with no dispatcher thread. null for every other arm.
		stream: StreamSetup? = null
	) {
		// Goal 10 dispatcher-cannot-approve-trains fix: resolve the SAME NetworkPerceptionPort /
		// NetworkActuatorPort instances the Koin-scoped KoogAgentFactory uses for its tools,
		// instead of constructing separate ones here. Previously this method built its own
		// DefaultNetworkPerceptionPort and refreshed it via snapshotCaptureHook below, while
		// KoogAgentFactory's perception tools read a DIFFERENT, never-refreshed Koin-scoped
		// instance — the LLM's perception tools therefore always saw
		// SimulationSnapshot.EMPTY regardless of actual simulation state.
		val perceptionPort = context.scope.get<NetworkPerceptionPort>()
		val actuatorPort = context.scope.get<NetworkActuatorPort>()

		// Issue #1155: the loop's own admission cap (4 on Červený Újezd, 2 on vyhybna). The applier,
		// the agent's prompt and — since Issue #1303 — the rule-based planner all take this value.
		val stationCapacity = StationCapacity(loop.stationCapacity)
		// SP2b.9 (Issue #566): plannerOverride allows callers to supply a specific planner
		// (e.g. KoogAgentPlanAdapter for AI examples) instead of the Koin binding. Issue #1303: the
		// binding is a factory that takes the capacity explicitly, so each context plans with its
		// own station's cap and never reads another context's declared StationCapacity.
		val planner = plannerOverride?.planner ?: context.scope.get<DispatcherPlanner> { parametersOf(stationCapacity) }
		val plannerTickSource = plannerOverride?.tickSource
		val routedPlannerAuthor = plannerOverride?.routedAuthor
		// SP2b.4 (Issue #559): scoped mode state that gates decisions per operator selection.
		// Null-tolerant: if the dispatcher-agent module is not loaded the applier falls back to
		// its pre-SP2b.4 behaviour (apply everything without consulting the mode state).
		val modeState = context.scope.getOrNull<DispatcherModeState>()
		// SP2c.17 (#840): correlation map and outcome channel for pushed outcome attribution.
		// Null-tolerant: if the dispatcher-agent module is not loaded these stay null and the
		// applier falls back to fire-and-forget behaviour (pre-SP2c.17 compatibility).
		val correlationMap = context.scope.getOrNull<CommandCorrelationMap>()
		// SP2c.20 follow-up (#843): scoped ActionOutcomeAggregator so per-action attribution
		// (author, phase, ApplyFailureCode) reaches a real consumer in production, not just tests.
		val actionOutcomeAggregator = context.scope.getOrNull<ActionOutcomeAggregator>()
		// Issue #847 round 4 (R4-5): the applier accepts exactly one ActionOutcomeSink and production
		// had already spent it on the aggregator, so DispatcherRunRecorder.onActionOutcome — which
		// fills emittedByActionType, rejectionsByCode, applyFailuresByCode and actionsByAuthor in the
		// per-run JSON — had no production caller at all, and every recorded snapshot was zeroes.
		// Fan out to both instead of choosing.
		val runRecorder = context.scope.getOrNull<DispatcherRunRecorder>()
		val actionOutcomeSink =
			CompositeActionOutcomeSink.of(
				actionOutcomeAggregator,
				runRecorder?.let { ActionOutcomeSink(it::onActionOutcome) },
				// Issue #1937: the last refusal per train, for the dispatcher dock.
				context.scope.getOrNull<LastRefusalBoard>()?.also { it.attach(loop::latestDispatchLoopSnapshot) }
			)
		val replay = stream?.replay
		val idleWatchdog = if (plannerOverride != null || replay != null) idleWorkWatchdogOf(context, stream) else null
		// Issue #1481: the LLM arm (the arm with a tick source) leaves the old command queue. Its cycles go
		// through the routing thread and the low-level queue; every other arm keeps the inline translator. Issue
		// #1482: a replay of an LLM run drains the same routed queue, fed from its recording.
		val offThreadArm = plannerTickSource != null || replay != null || routedPlannerAuthor != null
		// Issue #1588 (R44): the arm's route table, built here before run() and before the routing thread starts.
		val routeTable = armRouteTableOf(context, offThreadArm)
		val routed = if (offThreadArm) routedPipelineOf(context, loop, routeTable) else null
		// Issue #1588: the V2 tools pre-check on the same table and the same published snapshot as the routing thread.
		if (routed != null) context.scope.publish(v2ToolInputsOf(context, loop, routeTable))
		// Issue #1588: a mis-wired LLM arm (V2 without these inputs or without a routing hand-off) fails the run start
		// here, not lazily as silent cycles on the agent's first build.
		if (plannerTickSource != null) context.scope.get<KoogAgentFactory>().checkWiring(context)
		val capture = commandStreamCaptureOf(context, routed, stream, modeState)
		val replayFeeder = replayFeederOf(context, routed, capture, replay, routeTable)
		// Issue #1483: every other arm (the rule-based arms) left the old command queue too. The driver hands
		// each cycle's decisions over directly; the applier takes them at the control step (after the barrier
		// acquire on the lock-stepped console arm) and translates them inline. Issue #1620 removed the queue: a
		// routed arm's driver and applier get NoDecisionChannel.
		val decisions = decisionChannelOf(context, routed, correlationMap)
		// SP3.6 (#574 / #187): reject async/LLM planners when the controller provides no pacing.
		// NoOpSimulationController (rule-based console runs) has no speed cap, so an async planner
		// cannot honour the 2x real-time limit there. The AI console run passes
		// ThrottlingSimulationController (Issue #873) which provides real pacing headlessly; GUI
		// runs pass the DelegatingSimulationController paced by SimulationRunner (SP4.2, #564).
		// The rule-based planner is synchronous and exempt.
		assertPlannerPacingCompatible(planner, controller)

		// Issues #1304 and #1303: the cap SHOWN to the dispatcher is the station's own cap (4 on Cerveny
		// Ujezd) for every planner: the LLM prompt states it and the rule-based planner is built with it.
		// The applier's admission gate is the same value (Issue #1155, SP8).
		recordShownCapacity(context, loop)

		val applier =
			applierOf(
				context,
				loop,
				decisions,
				idleWatchdog?.let { IdleWorkWatchdogStep.commandSink(it, actionOutcomeSink) } ?: actionOutcomeSink,
				capture,
				ArmCommandPath(routed, routeTable),
				idleWatchdogStepArmed = idleWatchdog != null
			)
		evictReservationsOnRelease(context, applier)

		// SP0.11c (Issue #746): sim-to-driver pacing signal replacing the driver's old
		// Thread.sleep(1) wall-clock poll. AgentLoopDriver.runCycle() blocks on it instead
		// of polling, eliminating the pacing race that could stall admission entirely
		// under NoOpSimulationController (headless runs) — see SnapshotSignal's KDoc.
		// Declared in scope (Issue #847 round 4, R4-1) so the end-of-run summary can report how many
		// control ticks were coalesced away while the driver was busy inside an inference. That
		// number is the whole of round 3's unreconciled "301 control ticks vs 20-29 planner cycles".
		val driverSignal = DefaultSnapshotSignal().also { context.scope.publish(it) }
		// Issue #1155: KoogAgentFactory reads this when it builds the agent, so the prompt and the
		// cycle message state the cap this loop enforces (the applier above uses the same value).
		context.scope.publish(stationCapacity)

		val driver =
			AgentLoopDriver(
				perceptionPort = perceptionPort,
				planner = planner,
				commandQueue = decisions,
				controller = controller,
				dispatchLoopSensorPort = DefaultDispatchLoopSensorPort(loop::getLatestObservation),
				snapshotSignal = driverSignal,
				plannerTickSource = plannerTickSource,
				// Issue #847 round 4 (R4-5): DispatcherRunRecorder.onTick fills totalTicks and
				// ticksByOutcome — every tick-shaped field of the per-run JSON, and the one the
				// snapshot's own `ticksByOutcome.values.sum() == totalTicks` invariant is written
				// against. It previously had no production caller, so a recorded run reported zero
				// ticks no matter how long it ran.
				onTickRecord = runRecorder?.let { it::onTick },
				// Issue #1477: a cycle the LLM planner leaves without a tick outcome fails loudly and drops
				// its returned batch; its dispatching decisions reach the applier's own outcome sink (the
				// aggregator and the run recorder) as unattributed actions, so the run is not judged clean.
				droppedActionSink = actionOutcomeSink,
				// Issue #847 (SP2c.24): the grid's tickPeriodMs axis. Zero by default, so a run
				// that does not set the property paces exactly as it did before.
				tickPeriodMs = context.scope.get<DispatcherRunConfig>().tickPeriodMs,
				// Issue #1032: same liveness predicate passed to AgentDriverLoop below — lets a
				// cycle whose plan() call outlived the simulation discard its stale decision
				// instead of posting it and pacing against a controller for a dead run.
				isSimActive = loop::isSimActive,
				cycleHandOff = routed?.handOff,
				// Issue #1833: the V2 LLM arm starts a cycle only on an observation that shows what the last one did.
				settledPicture = settledPictureOf(context, routed, plannerTickSource),
				plannerAuthor = routedPlannerAuthor ?: ActionAuthor.RULE_BASED
			)
		// Issue #1032: declared in scope so ExampleRegistryDriverLoopWiringTest can pin the
		// wiring above — drop `isSimActive = loop::isSimActive` and the driver reverts to its
		// `{ true }` default, which flips that test red instead of silently disabling the
		// discard guard in production.
		context.scope.publish(driver)

		loop.snapshotCaptureHook = perceptionPort::captureSnapshot
		// The signal fires from controlStepListener — NOT from snapshotCaptureHook — because
		// ShuntingLoop.iteration() calls snapshotCaptureHook() BEFORE it publishes the
		// per-tick TickObservation (loop.getLatestObservation, read via dispatchLoopSensorPort
		// above) but calls controlStepListener AFTER. Signalling any earlier would let the
		// driver wake and read a stale TickObservation from the previous tick — confirmed via
		// a reproduced conflictEventCount regression during development of this fix.
		// Issue #847 round 3 (PR #891 defect B): reclaim routes nothing else can release — a
		// reservation owned by a train id the model invented, or one granted to a real train that
		// never travels it. Both are permanent otherwise: every release path in
		// PathReservationRegistry requires the train to consume the route, and the registry has no
		// timestamps, sweeper or TTL. MultiTrainLoop has releaseFreeResources() as its per-iteration
		// safety net; ShuntingLoop has no equivalent, which is why one round-2 run deadlocked with
		// Train #1 holding k1 and kA reserved and unoccupied for the rest of the run.
		// Declared in scope so the end-of-run summary can report its counters.
		val orphanSweeper = orphanSweeperOf(context, loop, perceptionPort, actuatorPort)
		context.scope.publish(orphanSweeper)

		// Issue #907: per-tick semaphore used when barrierControlStep = true to lock-step the
		// sim thread with the driver thread. One permit is released by the driver after each
		// real cycle; the sim thread acquires it before draining the queue, ensuring tick-N
		// decisions are in the queue when onControlStep() runs.
		val barrierSemaphore = if (barrierControlStep) Semaphore(0) else null

		// Issue #1585: the context's dispatcher runtime, created here (eagerly, on the wiring thread) and published
		// for the hosts. Its own flag is the driver loop's liveness: the loop's flag is down until the main process
		// starts, and the host starts the runtime before `run()`.
		val runtime = context.scope.get<DispatcherRuntime>()

		val dispatchStep =
			ControlStepListener {
				// Issue #1585 (closing #1574): a failure bound the driver or routing thread reported ends the run here,
				// on the simulation thread, through endRunByWatchdog; a paused run gets here only after its resume.
				if (runtime.endRunIfFailureBoundReached(context)) return@ControlStepListener
				driverSignal.signal()
				// Issue #907: when barrierControlStep is true, block until the driver has posted its
				// decisions for this tick before draining the queue. This is the same lock-step
				// ordering the determinism-test runner used (`RuleBasedDispatcherDeterminismRunner`, retired by #1620).
				// Issue #1585: through the runtime, which fails this step at once if no host started it.
				runtime.awaitControlStep()
				// Issue #1482: a replay posts the recording's batches of this tick before the drain.
				replayFeeder?.feed(loop.latestDispatchLoopSnapshot())
				// Issue #1624 (ruling D6): the queue figures around the drain; low at the drain's own boundary.
				runtime.sampleQueues(loop.latestDispatchLoopSnapshot().tick) {
					withDispatcherModeSampled(capture) { applier.onControlStep() }
				}
				// After the applier, so a route requested this tick is not judged stale before it
				// has had a single tick to be travelled.
				orphanSweeper.sweep()
			}
		// Issue #1485: the idle-work trigger wraps the whole step (applier plus sweeper) and checks after it.
		loop.controlStepListener = withIdleWork(dispatchStep, idleWatchdog, loop, context, modeState)
		// Issue #847 round 4 (R4-2): the driver action used to be a bare
		// `while (loop.isSimActive()) { driver.runCycle() }`, run as
		// `Thread { runBlocking { action() } }` with no uncaught-exception handler, so a single
		// escaped exception killed the dispatcher silently while the kernel — which knows nothing
		// about this thread — ticked on to the requested end time and the run still exited 0. Round
		// 3's run 1 went quiet after simTime=216s for exactly this reason. AgentDriverLoop counts and
		// logs each failure, survives transient ones, and gives up loudly on a persistent one.
		// Installed in the context's own AgentDriverLoopHolder so the end-of-run summary reports its
		// counters. Never Scope.declare it: in Koin 3.5 that leaked to later contexts (Issue #1317).
		val driverLoop =
			AgentDriverLoop(
				isActive = runtime::isActive,
				// Issue #1531: the run's model-profile read (started by an LLM example, never by a
				// rule-based one) is complete before the first cycle. The bound reference resolves the
				// holder here, not on the driver thread, which may run while the scope is closing.
				beforeFirstCycle = context.scope.get<ModelProfileHolder>()::await,
				// Issue #1585 (closing #1574): the shared failure bound ends the run, it does not go on dispatcher-less.
				onFailureBound = runtime::reportFailureBound,
				// Issue #907: when barrierControlStep is true, wrap runCycle to release the semaphore
				// exactly when the driver completes a full cycle (runCycle returned true — decisions
				// were sensed, decided, and posted). A no-op cycle (signal timeout, runCycle returns
				// false) must NOT release: if the barrier fires without a real decision batch in the
				// queue, onControlStep() drains an empty queue and the admission-cap race this barrier
				// exists to prevent re-opens. The sim thread stays blocked until the NEXT real cycle —
				// which is safe because the signal fires once per tick and the driver processes it.
				//
				// Shutdown safety: the ControlStepListener (where the sim thread blocks) runs INSIDE
				// ShuntingLoop.iteration(). The host stops the runtime (isActive() turns false) only after run()
				// returned, so the driver always wakes (the signal was fired before the block) and completes this
				// runCycle() before isActive() returns false. The runtime also opens the barrier whenever its
				// thread ends (Issue #1585). If runCycle() throws (only possible with an LLM planner; not possible
				// with the rule-based planner that is the only enabled-barrier use case), release the
				// semaphore defensively so the sim thread can unblock rather than deadlocking. This
				// also covers the AgentDriverLoop maxConsecutiveFailures exit (10 consecutive throws):
				// it is unreachable for the rule-based planner because runCycle() cannot throw, so the
				// driver thread never returns while the sim is blocked on the barrier.
				runCycle = runCycleOf(driver, barrierSemaphore)
			)
		context.scope.get<AgentDriverLoopHolder>().install(driverLoop)
		// Issue #1482: a replay runs no dispatcher thread and no routing thread, so it publishes no runtime.
		if (replay == null) {
			// Issue #1585 (#1571): the stop ends the run of the context's hand-off, routed or direct.
			runtime.install(routed, barrierSemaphore, decisions as? DirectDecisionHandOff) { driverLoop.run() }
			context.scope.publish(runtime)
		}
	}

	/**
	 * Where the driver posts and the applier drains (Issue #1483): a [DirectDecisionHandOff] for an arm without a
	 * [routed] pipeline (the rule-based arms), else [NoDecisionChannel] (Issue #1620): a routed arm's cycles take the
	 * routing hand-off and its applier drains the routed queue.
	 */
	private fun decisionChannelOf(
		context: DefaultSimulationContext,
		routed: RoutedPipeline?,
		correlationMap: CommandCorrelationMap?
	): DecisionChannel =
		when (routed) {
			// Issue #1585 (#1571 path 4): one per context, published so a test reaches it.
			null -> DirectDecisionHandOff(correlationMap).also { context.scope.publish(it) }

			else -> NoDecisionChannel
		}

	/**
	 * The [DispatchDecisionApplier] of [wireDispatcherAgent]: it drains [decisions] on [loop]'s control step through
	 * the context's network actuator, reports each outcome to [actionOutcomeSink], and on the routed path of [path]
	 * shows each drained command to [capture]. The network actuator, scoped GUI sink, mode state, approval gateway,
	 * correlation map and outcome channel are read from [context]'s scope here: the same scoped instances
	 * [wireDispatcherAgent] reads.
	 * [idleWatchdogStepArmed]: whether the step is wrapped in the idle-work step; if not, the hold port gets the
	 * hold clock (Issue #1580). [path]: the arm's routed pipeline and its table ([armRouteTableOf], Issue #1588),
	 * which the inline translator and the hold port read.
	 */
	private fun applierOf(
		context: DefaultSimulationContext,
		loop: ShuntingLoop,
		decisions: DecisionChannel,
		actionOutcomeSink: ActionOutcomeSink?,
		capture: CommandStreamCapture?,
		path: ArmCommandPath,
		idleWatchdogStepArmed: Boolean = false
	): DispatchDecisionApplier {
		val (routed, routeTable) = path
		// The scoped actuator: the instance wireDispatcherAgent reads for its perception and sweeper wiring.
		val actuatorPort = context.scope.get<NetworkActuatorPort>()
		// SP2b.6 (Issue #561): scoped sink that forwards each applied decision to the GUI
		// DispatcherControlPanel (the "Why this route?" button). Null-tolerant: console runs
		// resolve the hub but never attach a sink, so onDecisionApplied is a no-op there.
		val decisionListener = context.scope.getOrNull<DispatchDecisionListenerHub>()
		val semiAutoRows = context.scope.getOrNull<SemiAutoRowHolder>()
		// Issue #1619: the run end settles the open SEMI_AUTO rows; a routed arm's pipeline does it at its endRun.
		if (routed == null && semiAutoRows != null) context.onRunEnded { semiAutoRows.endRun() }
		return DispatchDecisionApplier(
			queue = decisions,
			networkActuator = actuatorPort,
			onApproveTrain = loop::approveQueuedTrain,
			// SP2c.18 (#841): live active-train count provider for apply-time cap enforcement.
			// loop.getApprovedTrains() returns the sim-thread-owned list as a snapshot; calling
			// .size on it on the sim thread (inside onControlStep) is safe and gives the live
			// count after any earlier approvals in the same drained batch.
			activeTrainCountProvider = { loop.getApprovedTrains().size },
			// Issue #1155: the station's own cap (4 on Červený Újezd), not vyhybna's default 2;
			// declared below for the agent's prompt too.
			maxConcurrentTrains = loop.stationCapacity,
			// Issue #1627: the apply-time cap refusal delegates to the loop's gate Start side, so the
			// run record opens the refused-entry wait of an approve_train this applier refuses first.
			onApplyTimeCapacityRefusal = loop::recordCapacityRefusedEntry,
			onBlockTransition = loop::incrementBlockTransition,
			onFailedReservation = loop::incrementFailedReservation,
			// Issue #1483 (ADR part 2 §2.5): the hold port, which the loop evaluates at every control step, and the
			// executor with the switch reading it refuses a produced SetSwitch on (#1480), from one factory (#1582).
			// Issue #1580: the hold clock only where the step is not wrapped in the idle-work step.
			commandExecution =
				publishedAgentArmCommandExecution(context, loop, actuatorPort, routeTable, idleWatchdogStepArmed)
					.also { attachQueueGauge(context, routed, it.emergencyQueue) },
			onDecisionApplied = decisionListener,
			modeState = context.scope.getOrNull<DispatcherModeState>(),
			// Issue #1619: the scoped SEMI_AUTO row holder; a reject is counted by the run recorder (operatorRejected).
			semiAutoRows = semiAutoRows,
			operatorRejectionSink = context.scope.getOrNull<DispatcherRunRecorder>(),
			correlationMap = context.scope.getOrNull<CommandCorrelationMap>(),
			outcomeSink = context.scope.getOrNull<AppliedOutcomeChannel>(),
			// Issue #1485: an armed idle-work trigger notes each command carried out on its way to the recorder.
			actionOutcomeSink = actionOutcomeSink,
			// Issue #1480: commands are translated against the tick's snapshot and drained in this step.
			snapshotSource = loop::latestDispatchLoopSnapshot,
			// Issue #1482: every drained command of the routed path is a railway event of the recording.
			commitObserver = capture?.let { it::onCommit } ?: {},
			routeTable = routeTable,
			routed = routed
		)
	}

	/**
	 * The driver loop's cycle (Issue #907): [driver]'s own when [barrierSemaphore] is `null`, else a cycle that
	 * releases the semaphore exactly when the driver completes a full cycle, and defensively when it throws (see
	 * the comment at the call site in [wireDispatcherAgent]).
	 */
	private fun runCycleOf(
		driver: AgentLoopDriver,
		barrierSemaphore: Semaphore?
	): suspend () -> Boolean {
		if (barrierSemaphore == null) return driver::runCycle
		return {
			try {
				val didWork = driver.runCycle()
				if (didWork) barrierSemaphore.release()
				didWork
			} catch (e: Throwable) {
				barrierSemaphore.release()
				throw e
			}
		}
	}

	/**
	 * The command stream of the run (Issue #1482): what an LLM run or its replay needs to record ([stream] given and
	 * the routed path wired), declared in scope so the run end can persist it and a replay can compare it; `null`
	 * for every other arm.
	 */
	private fun commandStreamCaptureOf(
		context: DefaultSimulationContext,
		routed: RoutedPipeline?,
		stream: StreamSetup?,
		modeState: DispatcherModeState?
	): CommandStreamCapture? {
		if (routed == null || stream == null) return null
		val modeIsAuto = { (modeState?.getEffectiveMode() ?: DispatcherMode.AUTO) == DispatcherMode.AUTO }
		return CommandStreamCapture(context, routed, stream.header, stream.endTime, modeIsAuto)
			.also { context.scope.publish(it) }
	}

	/**
	 * [drain] with the dispatcher mode sampled before and after it (Issue #1482, fix round 2): the recording says
	 * whether the mode ever left AUTO, as a replay runs in AUTO with no approver.
	 */
	private inline fun withDispatcherModeSampled(
		capture: CommandStreamCapture?,
		drain: () -> Unit
	) {
		capture?.noteDispatcherMode()
		drain()
		capture?.noteDispatcherMode()
	}

	/**
	 * The feeder of a replay (Issue #1482): posts [replay]'s recorded batches to [routed] at each control step,
	 * declared in scope so the replay can read its failure; `null` when the run is not a replay.
	 */
	private fun replayFeederOf(
		context: DefaultSimulationContext,
		routed: RoutedPipeline?,
		capture: CommandStreamCapture?,
		replay: CommandStreamRecording?,
		routeTable: RouteTable
	): RoutedReplayFeeder? {
		if (replay == null || routed == null || capture == null) return null
		// Issue #1588: the one table of the arm, the one the routed pipeline translates with.
		// Issue #1735: the emergency queue is built with the applier, after this feeder, so it is read at each feed.
		return RoutedReplayFeeder(replay, routed, routeTable, capture.log::nameOf) { armEmergencyQueue(context) }
			.also { context.scope.publish(it) }
	}

	/**
	 * The command stream setup of an LLM run (Issue #1482): its replay [header] and [endTime] and, for a replay, the
	 * [replay] recording.
	 */
	internal class StreamSetup(
		val header: ReplayHeader,
		val endTime: Double,
		val replay: CommandStreamRecording? = null
	)

	/**
	 * The network XML path and traffic of the LLM example [example] with generator seed [seed] (Issue #1482): what a
	 * replay of a run of that example re-simulates; `null` for an example that is not an LLM example.
	 */
	internal fun replayTargetOf(
		example: String,
		seed: Long
	): Pair<String, LoopTraffic>? =
		when (example) {
			ExampleNames.SHUNTING_LOOP_AI -> {
				BuiltinNetworks.VYHYBNA_XML_PATH to LoopTraffic.DEFAULT.copy(seed = seed)
			}

			ExampleNames.CERVENY_UJEZD_AI -> {
				BuiltinNetworks.CERVENY_UJEZD_XML_PATH to LoopTraffic.DEFAULT.copy(seed = seed)
			}

			ExampleNames.PRAHA_HLAVNI_NADRAZI_AI -> {
				BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH to
					prahaTraffic(arrayOf("example", example, "0", seed.toString()))
			}

			ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI -> {
				BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH to prahaPeakTraffic(seed, ArrivalDisturbance.Normal(seed))
			}

			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI -> {
				BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH to prahaLevel16Traffic(seed, ArrivalDisturbance.Normal(seed))
			}

			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI -> {
				BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH to prahaLevel16LateBunchedTraffic(seed)
			}

			else -> {
				null
			}
		}

	/**
	 * The replay header the running build has for a replay of a run of the LLM example [example] with generator
	 * [seed], armed with the effective idle bound [idleBoundSimSeconds] (Issue #1575). A replay takes the recorded
	 * bound, never a model profile's (Issue #1587): see `ReplayCommand`.
	 */
	internal fun runningReplayHeaderOf(
		example: String,
		seed: Long,
		idleBoundSimSeconds: Double
	): ReplayHeader? =
		replayTargetOf(example, seed)?.let { (xmlPath, _) ->
			ReplayHeader.running(seed, readExampleXml(xmlPath), idleBoundSimSeconds)
		}

	/**
	 * The replay header of a live LLM run of [context] on the network [xmlPath] with [traffic] (Issue #1575): its
	 * idle bound comes from the run's declared model profile (Issue #1587) and carries the traffic's longest planned
	 * dwell (Issue #1590).
	 */
	private fun runningReplayHeaderOf(
		context: DefaultSimulationContext,
		traffic: LoopTraffic,
		xmlPath: String
	): ReplayHeader =
		ReplayHeader.running(
			traffic.seed,
			readExampleXml(xmlPath),
			effectiveIdleBoundSimSeconds(
				context.scope.get<DispatcherModelProfile>(),
				traffic.longestPlannedDwellSeconds
			)
		)

	/**
	 * A replay of [recording], a run of the LLM example [example] (Issue #1482): the example's network and traffic,
	 * wired as the LLM arm is, but with no dispatcher thread and no routing thread. At every control step the
	 * [RoutedReplayFeeder] posts the recorded batches of that tick before the applier drains. The caller checks the
	 * header first ([runningReplayHeaderOf]).
	 *
	 * @throws ContextCreationException when [example] is not an LLM example
	 */
	internal fun replayContext(
		factory: SimulationContextFactory,
		example: String,
		recording: CommandStreamRecording
	): SimulationContext {
		val (xmlPath, traffic) =
			replayTargetOf(example, recording.header.seed)
				?: throw ContextCreationException("Replay needs a run of an LLM example; the run JSON names '$example'")
		return withExampleContext(factory, xmlPath) {
			val loop =
				ShuntingLoop(
					this,
					recording.requestedEndTime.toLong(),
					maxConcurrentTrains = traffic.maxConcurrentTrains,
					seed = traffic.generatorSeed,
					maxTrains = traffic.maxTrains,
					switchLegalPairsOnly = traffic.switchLegalPairsOnly,
					plannedArrivals = traffic.plannedArrivals
				)
			installTrainPlan(traffic, loop)
			wireDispatcherAgent(
				this,
				loop,
				NoOpSimulationController,
				stream = StreamSetup(recording.header, recording.requestedEndTime, replay = recording)
			)
			setMainProcess(loop)
		}
	}

	/** The settled-observation gate of a run with a V2 LLM planner (Issue #1833), `null` for every other arm. */
	private fun settledPictureOf(
		context: DefaultSimulationContext,
		routed: RoutedPipeline?,
		tickSource: KoogAgentPlanAdapter?
	): SettledPictureGate? {
		if (tickSource == null || routed == null) return null
		val surface =
			context.scope
				.get<DispatcherModelProfile>()
				.promptVariant.toolSurface
		return routed.current.settledPicture.takeIf { surface == ToolSurface.V2 }
	}

	/**
	 * The off-thread command path of the LLM arm on [loop] (Issue #1481): the context's scoped [RoutingHandOff],
	 * which the actuator tools post to, a routing thread that translates against the loop's latest published
	 * snapshot, and the low-level queue the applier drains. Declared in scope so wiring tests can reach it.
	 *
	 * [routeTable] is the table built at wiring ([armRouteTableOf], Issue #1588); the LLM arm's V1 commands do not
	 * read it, the V2 commands of #1588 PR 2 do.
	 */
	private fun routedPipelineOf(
		context: DefaultSimulationContext,
		loop: ShuntingLoop,
		routeTable: RouteTable
	): RoutedPipeline =
		RoutedPipeline(
			snapshotSource = loop::latestDispatchLoopSnapshot,
			routeTable = routeTable,
			handOff = context.scope.get<RoutingHandOff>(),
			// Issue #1619 (ruling F1): the routing thread reads the mode once per parent and holds a SEMI_AUTO row.
			semiAutoRows = context.scope.getOrNull<SemiAutoRowHolder>(),
			modeState = context.scope.getOrNull<DispatcherModeState>()
		).also {
			// Issue #1481: a run's routing state is closed at its RunEnded, before a second run can begin.
			it.closeRunsAtRunEnd(context)
			context.scope.publish(it)
		}

	/**
	 * Evict the duplicate-suppression guard's entries for a train once any of its blocks releases — see
	 * DispatchDecisionApplier.evictReservationsFor for why this must not stay permanent (bidirectional trains
	 * can legitimately re-reserve a hop). Extracted from [wireDispatcherAgent] unchanged (Issue #1485).
	 */
	private fun evictReservationsOnRelease(
		context: DefaultSimulationContext,
		applier: DispatchDecisionApplier
	) {
		context.getRoutingServices().getPathReservationService().addBlockOccupancyListener(
			object : BlockOccupancyListener {
				override fun onBlockOccupancyChanged(event: BlockOccupancyEvent) {
					if (event.type == BlockOccupancyEventType.BLOCK_RELEASED) {
						event.trainId?.let(applier::evictReservationsFor)
					}
				}
			}
		)
	}

	/**
	 * [step] wrapped in the run watchdog's idle-work trigger when [watchdog] is armed (Issue #1485), else [step]
	 * itself. The trigger checks after the whole step, with [loop]'s actionable work and [modeState]'s mode.
	 */
	private fun withIdleWork(
		step: ControlStepListener,
		watchdog: IdleWorkWatchdog?,
		loop: ShuntingLoop,
		context: DefaultSimulationContext,
		modeState: DispatcherModeState?
	): ControlStepListener =
		watchdog?.let { IdleWorkWatchdogStep(step, loop::hasActionableWork, context, it, modeState) } ?: step

	/**
	 * The idle clock of the run watchdog's idle-work trigger for an LLM example's [context] (Issue #1485, ruling
	 * R8): armed where a model dispatches -- [wireDispatcherAgent] with a planner override -- and never on a
	 * rule-based control arm. A live run's bound is [effectiveIdleBoundSimSeconds] of its declared model profile
	 * (Issue #1587) and of the traffic's longest planned dwell (Issue #1590), the one the run's replay header records
	 * (Issue #1575); a replay takes the bound its recording carries: a `-D` or profile bound is ignored on replay
	 * (ruling F3). Without a [stream], the profile's bound alone.
	 */
	private fun idleWorkWatchdogOf(
		context: DefaultSimulationContext,
		stream: StreamSetup?
	): IdleWorkWatchdog =
		IdleWorkWatchdog(
			stream?.header?.idleBoundSimSeconds
				?: effectiveIdleBoundSimSeconds(context.scope.get<DispatcherModelProfile>())
		)

	/**
	 * Train specs shared by the console and GUI multi-train examples:
	 * three trains (A→B, B→A, A→B) entering one time unit apart.
	 */
	private val multiTrainSpecs =
		listOf(
			MultiTrainLoop.TrainSpec(inName = "A", outName = "B", inTime = 0.0, length = 40.0),
			MultiTrainLoop.TrainSpec(inName = "B", outName = "A", inTime = 1.0, length = 40.0),
			MultiTrainLoop.TrainSpec(inName = "A", outName = "B", inTime = 2.0, length = 40.0)
		)

	/**
	 * Shared body of the console and GUI multi-train examples; they differ only in
	 * real-time synchronization (the GUI needs it for smooth 1x animation).
	 */
	private fun createMultiTrainLoop(
		factory: SimulationContextFactory,
		args: Array<String>,
		enableRealTimeSync: Boolean
	): SimulationContext {
		val endTime = if (args.size >= 3) args[2].toLong() else 300L
		return withExampleContext(factory) {
			val process = MultiTrainLoop(this, endTime, multiTrainSpecs, enableRealTimeSync = enableRealTimeSync)
			(getCollisionServices().getCollisionDetectionService() as? DefaultCollisionDetectionService)
				?.registerTrainSnapshotProvider(process::getTrainSnapshot)
			setMainProcess(process)
		}
	}

	/**
	 * Creates a console-based multi-train shunting loop example with three simultaneous trains.
	 */
	private fun createMultiTrainLoopExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext = createMultiTrainLoop(factory, args, enableRealTimeSync = false)

	/**
	 * Creates a GUI-based multi-train shunting loop example with three simultaneous trains.
	 */
	private fun createMultiTrainLoopGuiExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext = createMultiTrainLoop(factory, args, enableRealTimeSync = true)

	/**
	 * Shared body of the console and GUI three-train examples; they differ only in
	 * real-time synchronization (the GUI needs it for smooth 1x animation).
	 */
	private fun createThreeTrainLoop(
		factory: SimulationContextFactory,
		args: Array<String>,
		enableRealTimeSync: Boolean
	): SimulationContext {
		val endTime = if (args.size >= 3) args[2].toLong() else 300L
		return withExampleContext(factory) {
			val process = ThreeTrainLoop(this, endTime, enableRealTimeSync = enableRealTimeSync)
			(getCollisionServices().getCollisionDetectionService() as? DefaultCollisionDetectionService)
				?.registerTrainSnapshotProvider(process::getTrainSnapshot)
			setMainProcess(process)
		}
	}

	/**
	 * Creates a console-based three-train shunting loop prototype (Issue #584).
	 */
	private fun createThreeTrainLoopExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext = createThreeTrainLoop(factory, args, enableRealTimeSync = false)

	/**
	 * Creates a GUI-based three-train shunting loop prototype (Issue #584).
	 */
	private fun createThreeTrainLoopGuiExample(
		factory: SimulationContextFactory,
		args: Array<String>
	): SimulationContext = createThreeTrainLoop(factory, args, enableRealTimeSync = true)
}

/**
 * Tells the metrics and the observation projector which cap the dispatcher is shown (Issues #1303
 * and #1304): the loop's own station cap, for every planner. The projector's value feeds the prompt's
 * `capacity:` line and the validator's capacity check.
 */
private fun recordShownCapacity(
	context: DefaultSimulationContext,
	loop: ShuntingLoop
) {
	context.getMetricsServices().getMetricsCollectionService().recordCapacity(loop.stationCapacity, loop.topologyCapacity)
	context.scope.get<DispatcherObservationProjector>().capacity = loop.stationCapacity
	// Issue #1616: every agent-stack arm (control arm, LLM arm, its scripted twins and a replay) records the R40 count.
	wireConflictOverlapCount(context)
}
