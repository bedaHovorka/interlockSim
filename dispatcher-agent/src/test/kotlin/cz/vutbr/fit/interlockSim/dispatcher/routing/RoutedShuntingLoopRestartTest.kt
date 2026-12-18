/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): a stopped and restarted run of the LLM arm on the same context keeps its dispatcher.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotSameInstanceAs
import cz.vutbr.fit.interlockSim.BuiltinNetworks
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.replay.RailwayEventKind
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.DefaultSnapshotSignal
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.planner.RuleBasedPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.runWithDispatcher
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.DefaultDispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * A GUI Stop and Start of an LLM example on the same context (Issue #1481, fix round 1, Copilot thread AsL31):
 * the routed pipeline and the applier live as long as the context, the run is started twice, and the second run
 * has a working dispatcher and nothing of the first. Wired as the LLM arm is, through the production run bracket
 * (a [DispatcherRuntime] per run, Issue #1585, which brackets the driver with [withRoutingThread]), with the
 * rule-based planner (no model) and lock-step pacing ([RoutedLockStep]).
 *
 * A loop cannot run twice (its process stays terminated), so the second run wires a fresh loop on the same
 * context; the pipeline and the applier, which production builds once per context, are shared by both runs.
 * Between the runs a batch is left in the first run's low-level queue (posted after its last drain) and a cycle
 * is handed over after its routing thread stopped: neither may reach the second run.
 */
@Tag("integration-test")
class RoutedShuntingLoopRestartTest : DispatcherKoinTestBase() {
	private lateinit var context: DefaultSimulationContext
	private lateinit var loop: ShuntingLoop

	/** The lock-step of the run in progress: each run is paced afresh, as it starts afresh. */
	private var lockStep = RoutedLockStep()
	private val hooks =
		object : RoutingThreadHooks {
			override fun afterPost(batch: LowLevelBatch) = lockStep.hooks.afterPost(batch)
		}
	private val pipeline =
		RoutedPipeline(snapshotSource = { loop.latestDispatchLoopSnapshot() }, hooks = hooks, routeTable = RouteTable.EMPTY)
	private val oldQueue = ActuatorCommandQueue(correlationMap = CommandCorrelationMap())

	/** The drain's commit observer: the capture's, in the capture test (Issue #1482, fix round 1). */
	private var commitObserver: (CommandCommit) -> Unit = {}

	private val applier by lazy {
		DispatchDecisionApplier(
			queue = oldQueue,
			networkActuator = DefaultNetworkActuatorPort(env = context),
			onApproveTrain = { loop.approveQueuedTrain(it) },
			activeTrainCountProvider = { loop.getApprovedTrains().size },
			maxConcurrentTrains = loop.stationCapacity,
			snapshotSource = { loop.latestDispatchLoopSnapshot() },
			commitObserver = { commitObserver(it) },
			routed = pipeline,
			routeTable = RouteTable.EMPTY
		)
	}

	@Test
	fun `a second run on the same context routes and drains with no carry-over from the first`() {
		context = TestFixtures.newShuntingSimulationContext().tracked()
		context.getInOuts()
		// As production wires it (ExampleRegistry.routedPipelineOf): a run's routing state closes at its RunEnded.
		pipeline.closeRunsAtRunEnd(context)

		runOnce()
		val firstRun = pipeline.current
		leaveRunOneLeftovers()
		val firstRunStamps = firstRun.stamps.stamps()
		runOnce()
		val secondRunStamps = pipeline.stamps.stamps()

		assertThat(firstRunStamps.size, name = "run 1 commands drained").isGreaterThan(0)
		assertThat(secondRunStamps.size, name = "run 2 commands drained").isGreaterThan(0)
		assertThat(secondRunStamps.first().seq, name = "run 2 first seq").isEqualTo(0L)
		assertThat(secondRunStamps.first().cycleId, name = "run 2 first cycle id").isEqualTo(1L)
		// Run 2's control steps before its driver thread starts must not drain run 1's state into either log.
		assertThat(firstRun.stamps.stamps(), name = "run 1's log after run 2").isEqualTo(firstRunStamps)
		assertThat(pipeline.current, name = "run 2's state").isNotSameInstanceAs(firstRun)
		assertThat(leftovers(firstRun.stamps.stamps()), name = "leftovers in run 1's log").isEmpty()
		assertThat(leftovers(secondRunStamps), name = "leftovers in run 2's log").isEmpty()
	}

	/**
	 * Issue #1482, fix round 1 (review finding I6): the capture is per run. Each run's recording is frozen at its own
	 * run end and holds only that run: its trains, its events, its author counters and its stamps from seq 0; the
	 * second run's trains are numbered from T1 again.
	 */
	@Test
	fun `each run on the same context is captured on its own with no carry-over`() {
		context = TestFixtures.newShuntingSimulationContext().tracked()
		context.getInOuts()
		pipeline.closeRunsAtRunEnd(context)
		val capture =
			CommandStreamCapture(
				context,
				pipeline,
				ReplayHeader.running(
					seed = 0L,
					networkXml = BuiltinNetworks.VYHYBNA_XML,
					idleBoundSimSeconds = IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS
				),
				END_TIME.toDouble()
			)
		commitObserver = capture::onCommit

		runOnce()
		val first = checkNotNull(capture.latestRun())
		runOnce()
		val second = checkNotNull(capture.latestRun())

		assertThat(first.generation, name = "run 1 generation").isEqualTo(1L)
		assertThat(second.generation, name = "run 2 generation").isEqualTo(2L)
		assertThat(first.commands.size, name = "run 1 commands").isGreaterThan(0)
		assertThat(second.commands.size, name = "run 2 commands").isGreaterThan(0)
		assertThat(second.commands.first().seq, name = "run 2 first seq").isEqualTo(0L)
		assertThat(second.log.trains.intersect(first.log.trains.toSet()), name = "run 1 trains in run 2").isEmpty()
		assertThat(second.log.trains.size, name = "run 2 trains").isGreaterThan(0)
		assertThat(second.log.ordinalName(second.log.trains.first()), name = "run 2 first train").isEqualTo("T1")
		assertThat(
			first.log.authorCounters.values
				.sum(),
			name = "run 1 commits"
		).isEqualTo(first.commands.size.toLong())
		assertThat(
			second.log.authorCounters.values
				.sum(),
			name = "run 2 commits"
		).isEqualTo(second.commands.size.toLong())
		val secondCommits = second.log.events.count { it.kind == RailwayEventKind.COMMIT || it.kind == RailwayEventKind.DENY }
		assertThat(secondCommits, name = "run 2 commit events").isEqualTo(second.commands.size)
	}

	private fun leftovers(stamps: List<CommandStamp>): List<CommandStamp> =
		stamps.filter { (it.command as? LowLevelCommand.AdmitTrain)?.train?.startsWith(LEFTOVER) == true }

	/** Wires a fresh loop on the context, as the LLM arm is wired, and runs it to its end. */
	private fun runOnce() {
		loop = ShuntingLoop(context, END_TIME)
		val lockStep = RoutedLockStep().also { lockStep = it }
		val perception = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains)
		val signal = DefaultSnapshotSignal()
		val driver =
			AgentLoopDriver(
				perceptionPort = perception,
				planner = lockStep.planner(RuleBasedPlanAdapter(RuleBasedDispatcher(loop.stationCapacity))),
				commandQueue = oldQueue,
				controller = NoOpSimulationController,
				dispatchLoopSensorPort = DefaultDispatchLoopSensorPort(loop::getLatestObservation),
				snapshotSignal = signal,
				isSimActive = loop::isSimActive,
				cycleHandOff = pipeline.handOff
			)
		val running = loop
		running.snapshotCaptureHook = perception::captureSnapshot
		running.controlStepListener =
			ControlStepListener {
				applier.onControlStep()
				lockStep.step(signal)
			}
		// Issue #1585: the runtime is single-use, so each run gets its own; the pipeline stays shared.
		val runtime = DispatcherRuntime()
		runtime.install(routed = pipeline) {
			while (runtime.isActive) {
				if (driver.runCycle()) lockStep.cycleDone()
			}
		}
		context.setMainProcess(running)
		runWithDispatcher(runtime) { context.run() }
	}

	/** A batch in run 1's low-level queue after its last drain, and a cycle handed over after its routing stopped. */
	private fun leaveRunOneLeftovers() {
		val tick = loop.latestDispatchLoopSnapshot().tick
		val parent =
			RoutedDecision(
				DispatchDecision.ApproveTrain("${LEFTOVER}1"),
				CommandCorrelationMap.CommandAndTick(CommandId(Long.MAX_VALUE), 0L, ActionAuthor.LLM, "")
			)
		val command = LowLevelCommand.AdmitTrain("${LEFTOVER}1", ActionAuthor.LLM, 0L)
		pipeline.ledger.register(command, parent)
		pipeline.queue.post(LowLevelBatch(cycleId = 1L, observedTick = tick, snapshotTick = tick, listOf(command)))
		val lateCycle = listOf(DispatchDecision.ApproveTrain("${LEFTOVER}2"))
		pipeline.handOff.handOverCycle(tick, lateCycle, ActionAuthor.LLM, "")
	}

	private companion object {
		const val END_TIME = 120L
		const val LEFTOVER = "LEFTOVER"
	}
}
