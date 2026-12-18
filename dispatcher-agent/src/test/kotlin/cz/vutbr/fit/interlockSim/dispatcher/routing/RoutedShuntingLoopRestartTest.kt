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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotSameInstanceAs
import assertk.assertions.isNull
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
 * A GUI Stop and Start of an LLM example (Issue #1481, fix round 1, Copilot thread AsL31; converted for Issue #1585
 * PR 2, closing #1571 path 2). Since owner ruling R43 a Start after Stop runs a fresh context, and the run identity
 * is the context: each run here gets its own context with its own loop, routed pipeline, hand-off and applier, as
 * production builds them once per context. Wired as the LLM arm is, through the production run bracket (a
 * [DispatcherRuntime] per run, which brackets the driver with [withRoutingThread]), with the rule-based planner (no
 * model) and lock-step pacing ([RoutedLockStep]).
 *
 * Path 2 of #1571: a driver of run 1 that outlives its simulation used to drain into run 1's routing run from run 2's
 * control steps, because the pipeline was shared. Between the runs a batch is left in the first run's low-level
 * queue (posted after its last drain) and a cycle is offered to its hand-off after its run ended: the cycle is
 * refused and counted, the batch is never drained, nothing reaches the second run, and the first run's pipeline
 * refuses a second start. None of it depends on thread timing.
 *
 * Before #1585 this test ran both runs on one context with one shared pipeline (its per-run reset); that reset is
 * gone, because no context runs twice.
 */
@Tag("integration-test")
class RoutedShuntingLoopRestartTest : DispatcherKoinTestBase() {
	/** One run's own world: everything production builds once per context. */
	private inner class Run(
		val context: DefaultSimulationContext
	) {
		lateinit var loop: ShuntingLoop
		val lockStep = RoutedLockStep()
		val pipeline =
			RoutedPipeline(
				snapshotSource = { loop.latestDispatchLoopSnapshot() },
				hooks =
					object : RoutingThreadHooks {
						override fun afterPost(batch: LowLevelBatch) = lockStep.hooks.afterPost(batch)
					},
				routeTable = RouteTable.EMPTY
			)
		private val oldQueue = ActuatorCommandQueue(correlationMap = CommandCorrelationMap())

		/** The drain's commit observer: the capture's, in the capture test (Issue #1482, fix round 1). */
		var commitObserver: (CommandCommit) -> Unit = {}

		val applier by lazy {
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

		init {
			context.getInOuts()
			// As production wires it (ExampleRegistry.routedPipelineOf): the routing run closes at its RunEnded.
			pipeline.closeRunsAtRunEnd(context)
		}

		/** Wires the loop on the context, as the LLM arm is wired, and runs it to its end. */
		fun runToEnd() {
			loop = ShuntingLoop(context, END_TIME)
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
			val runtime = DispatcherRuntime()
			runtime.install(routed = pipeline) {
				while (runtime.isActive) {
					if (driver.runCycle()) lockStep.cycleDone()
				}
			}
			context.setMainProcess(running)
			runWithDispatcher(runtime) { context.run() }
		}
	}

	private fun newRun() = Run(TestFixtures.newShuntingSimulationContext().tracked())

	@Test
	fun `a run on a fresh context routes and drains with no carry-over from the run before`() {
		val first = newRun()
		first.runToEnd()
		val firstRunStamps = first.pipeline.stamps.stamps()
		val lateCycle = leaveRunOneLeftovers(first)
		val second = newRun()
		second.runToEnd()
		val secondRunStamps = second.pipeline.stamps.stamps()

		assertThat(firstRunStamps.size, name = "run 1 commands drained").isGreaterThan(0)
		assertThat(secondRunStamps.size, name = "run 2 commands drained").isGreaterThan(0)
		assertThat(secondRunStamps.first().seq, name = "run 2 first seq").isEqualTo(0L)
		assertThat(secondRunStamps.first().cycleId, name = "run 2 first cycle id").isEqualTo(1L)
		// Run 2's control steps must not drain run 1's state into either log.
		assertThat(first.pipeline.stamps.stamps(), name = "run 1's log after run 2").isEqualTo(firstRunStamps)
		assertThat(second.pipeline.current, name = "run 2's state").isNotSameInstanceAs(first.pipeline.current)
		assertThat(second.pipeline.handOff, name = "run 2's hand-off").isNotSameInstanceAs(first.pipeline.handOff)
		assertThat(leftovers(first.pipeline.stamps.stamps()), name = "leftovers in run 1's log").isEmpty()
		assertThat(leftovers(secondRunStamps), name = "leftovers in run 2's log").isEmpty()
		assertThat(lateCycle, name = "the late cycle handed over").isNull()
		assertThat(first.pipeline.handOff.refusedPosts, name = "posts refused by run 1's hand-off").isEqualTo(1L)
		assertThat(second.pipeline.handOff.refusedPosts, name = "posts refused by run 2's hand-off").isEqualTo(0L)
		assertFailure { first.pipeline.start() }.isInstanceOf(IllegalStateException::class)
	}

	/**
	 * Issue #1482, fix round 1 (review finding I6): the capture is per run. Each run's recording is frozen at its own
	 * run end and holds only that run: its trains, its events, its author counters and its stamps from seq 0; the
	 * second run's trains are numbered from T1 again. Since #1585 each run has its own context and capture.
	 */
	@Test
	fun `each run on a fresh context is captured on its own with no carry-over`() {
		val firstRun = newRun()
		val firstCapture = captureOf(firstRun)
		firstRun.runToEnd()
		val first = checkNotNull(firstCapture.latestRun())
		val secondRun = newRun()
		val secondCapture = captureOf(secondRun)
		secondRun.runToEnd()
		val second = checkNotNull(secondCapture.latestRun())

		assertThat(first.generation, name = "run 1 generation").isEqualTo(1L)
		assertThat(second.generation, name = "run 2 generation").isEqualTo(1L)
		assertThat(first.commands.size, name = "run 1 commands").isGreaterThan(0)
		assertThat(second.commands.size, name = "run 2 commands").isGreaterThan(0)
		assertThat(second.commands.first().seq, name = "run 2 first seq").isEqualTo(0L)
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

	private fun captureOf(run: Run): CommandStreamCapture =
		CommandStreamCapture(
			run.context,
			run.pipeline,
			ReplayHeader.running(
				seed = 0L,
				networkXml = BuiltinNetworks.VYHYBNA_XML,
				idleBoundSimSeconds = IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS
			),
			END_TIME.toDouble()
		).also { run.commitObserver = it::onCommit }

	private fun leftovers(stamps: List<CommandStamp>): List<CommandStamp> =
		stamps.filter { (it.command as? LowLevelCommand.AdmitTrain)?.train?.startsWith(LEFTOVER) == true }

	/**
	 * A batch in run 1's low-level queue after its last drain, and a cycle offered to its hand-off after its run
	 * ended (a late cycle of a driver that outlived its simulation); returns what the hand-off made of the cycle.
	 */
	private fun leaveRunOneLeftovers(run: Run): HighLevelCycleBatch? {
		val tick = run.loop.latestDispatchLoopSnapshot().tick
		val parent =
			RoutedDecision(
				DispatchDecision.ApproveTrain("${LEFTOVER}1"),
				CommandCorrelationMap.CommandAndTick(CommandId(Long.MAX_VALUE), 0L, ActionAuthor.LLM, "")
			)
		val command = LowLevelCommand.AdmitTrain("${LEFTOVER}1", ActionAuthor.LLM, 0L)
		run.pipeline.ledger.register(command, parent)
		run.pipeline.queue.post(LowLevelBatch(cycleId = 1L, observedTick = tick, snapshotTick = tick, listOf(command)))
		val lateCycle = listOf(DispatchDecision.ApproveTrain("${LEFTOVER}2"))
		return run.pipeline.handOff.handOverCycle(tick, lateCycle, ActionAuthor.LLM, "")
	}

	private companion object {
		const val END_TIME = 120L
		const val LEFTOVER = "LEFTOVER"
	}
}
