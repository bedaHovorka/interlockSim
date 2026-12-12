/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Test utility: the test-only lagged inline translator (Issue #1480, ADR part 1 §6)
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.command.EmergencyCycle
import cz.vutbr.fit.interlockSim.command.EmergencyChannel
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.ArmLoopHooks
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HighLevelCommandSource
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommandExecutor
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.command.armCommandExecution
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.command.translate.TranslationRefusal
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.applyInlineCommit

/**
 * The test-only lagged inline translator of command-model ADR part 1 §6 (Issue #1480): on the simulation
 * thread it translates a tick's commands at that tick N, and holds the batch back so that the drain of tick
 * D = N + [lag] takes it. Inline CI twins have N = D, and a threaded run cannot choose N, so this is the
 * seam that makes a replay read the ring buffer: #1482's `ReplayRailwayOutcomeTest` records runs with
 * `lag` in 0..3 (3 gives `STALE_SNAPSHOT`). Production arms never use it.
 *
 * Not thread-safe: called on the simulation thread only.
 *
 * @property lag m, the number of control steps between the translation and the drain; at least 0
 * @since Issue #1480 (Goal 9B SP5.7)
 */
class LaggedInlinePipeline(
	val lag: Int,
	private val routeTable: RouteTable,
	executor: LowLevelCommandExecutor,
	/**
	 * The arm's emergency channel (Issue #1484): a restricting command the translator gives is posted to it at once,
	 * not lagged, and the drain of this tick carries it out first. `null`: such a command is refused at translation.
	 */
	val emergency: EmergencyChannel? = null
) {
	init {
		require(lag >= 0) { "The lag is a number of control steps, at least 0; got $lag" }
	}

	private val queue = LowLevelCommandQueue()
	private val drain = LowLevelDrain(queue, executor, emergency = emergency)
	private val held = ArrayDeque<Pair<Long, LowLevelBatch>>()

	/**
	 * One control step at tick [snapshot.tick]: translates [commands] against [snapshot] (N) and holds
	 * the batch for drain N + [lag]; then posts every held batch that is due and drains, so the drain of
	 * this tick takes the batches translated [lag] steps earlier. [onCommit] sees each command right after
	 * it is carried out.
	 */
	fun step(
		snapshot: DispatchLoopSnapshot,
		commands: List<HighLevelCommand>,
		author: ActionAuthor?,
		cycleId: Long,
		onCommit: (CommandCommit) -> Unit = {}
	): LaggedStep {
		val translation = CommandTranslator.translate(snapshot, routeTable, commands, author, cycleId)
		if (translation.batch.commands.isNotEmpty()) held.addLast(snapshot.tick + lag to translation.batch)
		while (held.isNotEmpty() && held.first().first <= snapshot.tick) {
			queue.post(held.removeFirst().second)
		}
		val channel = emergency
		val noChannel =
			if (channel == null) {
				translation.emergency.map { command ->
					TranslationRefusal(
						command.parentSeq,
						commands[command.parentSeq.toInt()],
						snapshot.tick,
						Denial.Plain(DenialCode.DROPPED_INVALID, "This seam has no emergency channel")
					)
				}
			} else {
				translation.emergency.forEach { channel.queue.post(it, EmergencyCycle(cycleId, snapshot.tick, snapshot.tick)) }
				emptyList()
			}
		return LaggedStep(translation.refusals + noChannel, drain.drainAt(snapshot.tick, onCommit))
	}
}

/**
 * One step of a [LaggedInlinePipeline]: the translator's refusals of this tick's commands and the commits
 * of this tick's drain (of batches translated [LaggedInlinePipeline.lag] steps earlier).
 */
data class LaggedStep(
	val refusals: List<TranslationRefusal>,
	val commits: List<CommandCommit>
)

/**
 * Wires [source] as [loop]'s only dispatcher through a [LaggedInlinePipeline] with lag [lag], keeping the
 * loop's counters as the inline wiring does (`applyInlineCommit`), and its hold port too (a
 * [DefaultTrainLifecyclePort] on the same actuator, the loop's hold evaluator, Issue #1483). With `lag` 0 it is
 * the inline CI twin (`wireInlineCommandSource`).
 *
 * @return the pipeline, so a test can read its stamps through [commitObserver]
 */
fun wireLaggedCommandSource(
	env: SimulationContext,
	loop: ShuntingLoop,
	source: HighLevelCommandSource,
	lag: Int,
	routeTable: RouteTable = RouteTable.EMPTY,
	author: ActionAuthor = ActionAuthor.LLM,
	commitObserver: (CommandCommit) -> Unit = {}
): LaggedInlinePipeline {
	val perception = DefaultNetworkPerceptionPort(env = env, activeTrains = loop::getApprovedTrains)
	val actuator = DefaultNetworkActuatorPort(env = env)
	// Issue #1483: the hold port on the same actuator, evaluated by the loop, as the inline wiring has it; built
	// with the executor by the shared factory (Issue #1582).
	val execution =
		armCommandExecution(
			env = env,
			routeTable = routeTable,
			actuator = actuator,
			loop =
				ArmLoopHooks(
					admitTrain = loop::approveQueuedTrain,
					approvedTrains = loop::getApprovedTrains,
					snapshotSource = loop::latestDispatchLoopSnapshot,
					installHoldEvaluator = { loop.holdEvaluator = it }
				),
			// Issue #1580: no idle-work step here, so the hold port gets the hold clock.
			idleWatchdogStepArmed = false
		)
	val pipeline = LaggedInlinePipeline(lag, routeTable, execution.executor, execution.emergencyChannel)
	loop.snapshotCaptureHook = perception::captureSnapshot
	loop.controlStepListener =
		ControlStepListener {
			val planning = loop.latestDispatchLoopSnapshot()
			pipeline.step(planning, source.commandsAt(planning), author, cycleId = planning.tick) { commit ->
				commitObserver(commit)
				loop.applyInlineCommit(commit)
			}
		}
	return pipeline
}
