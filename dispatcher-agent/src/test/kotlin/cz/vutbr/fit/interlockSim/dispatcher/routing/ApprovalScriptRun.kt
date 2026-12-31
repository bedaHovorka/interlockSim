/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.IdleWorkWatchdogStep
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandOutcomeText
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleMessageRenderer
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.sim.RunAccountingEvent
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.onRunAccountingEvent

/** How the approvals of an [ApprovalScriptRun] reach the applier. */
enum class ApprovalPath {
	/** A decision of the inline queue, translated in the control step. */
	INLINE,

	/** A routed parent without a V2 call: the V1 tools of the LLM arm. */
	ROUTED_V1,

	/** A routed parent with its V2 call: the V2 tools of the LLM arm. */
	ROUTED_V2,

	/** All approvals of a step are the parts of one routed parent. */
	ROUTED_ONE_PARENT
}

/**
 * Approvals on a real `vyhybna.xml` [ShuntingLoop] with a station capacity of two (Issue #1923): once three trains are
 * queued, each control step posts the approvals of one entry of [script]. `A`, `B` and `C` are the first three queued
 * trains, any other letter is a train the station does not know. No train gets a route, so no approved train leaves.
 *
 * @param liveCount whether the applier has the live train count, as every production wiring; without it only the gate
 *   of the loop refuses
 * @param idleWatchdog hears the action outcomes as the LLM arm's idle clock does; it is asked before each step
 */
class ApprovalScriptRun(
	private val context: DefaultSimulationContext,
	private val path: ApprovalPath,
	private val script: List<String>,
	private val liveCount: Boolean = true,
	private val idleWatchdog: IdleWorkWatchdog? = null
) {
	private val loop = ShuntingLoop(context, endTime = END_TIME, maxConcurrentTrains = CAPACITY)
	private val correlationMap = CommandCorrelationMap()
	private val queue = DirectDecisionHandOff(correlationMap)
	private val channel = AppliedOutcomeChannel()
	private val pipeline =
		RoutedPipeline(snapshotSource = loop::latestDispatchLoopSnapshot, routeTable = RouteTable.EMPTY)
			.takeIf { path != ApprovalPath.INLINE }
	private var names: Map<Char, String> = emptyMap()
	private var nextStep = 0
	private var ids = 0L

	/** The outcomes the next cycle message reads, per step of the script. */
	val outcomes: MutableList<List<AppliedOutcome>> = mutableListOf()

	/** Every action outcome (what the run JSON counts and the idle clock hears), in order. */
	val actionOutcomes: MutableList<ActionOutcome> = mutableListOf()

	/** The letters of the approvals the GUI's decision listener heard, in order. */
	val decisionsApplied: MutableList<Char> = mutableListOf()

	/** The commit results of the drained commands, in order. */
	val commits: MutableList<CommitResult> = mutableListOf()

	/** The refused-entry waits that started, by letter. */
	val waitsStarted: MutableList<Char> = mutableListOf()

	/** The number of script steps carried out before [idleWatchdog] fired; `null` while it has not. */
	var idleFiredAfterSteps: Int? = null
		private set

	/** The letters of the trains approved at the end. */
	var approvedAtEnd: List<Char> = emptyList()
		private set

	private val recorded = ActionOutcomeSink { actionOutcomes += it }

	private val applier =
		DispatchDecisionApplier(
			queue = queue,
			networkActuator = DefaultNetworkActuatorPort(env = context),
			onApproveTrain = loop::approveQueuedTrain,
			activeTrainCountProvider = if (liveCount) ({ loop.getApprovedTrains().size }) else null,
			onApplyTimeCapacityRefusal = loop::recordCapacityRefusedEntry,
			maxConcurrentTrains = loop.stationCapacity,
			onDecisionApplied = { decisionsApplied += letterOf((it as HighLevelCommand.ApproveTrain).train) },
			correlationMap = correlationMap,
			outcomeSink = channel,
			actionOutcomeSink = idleWatchdog?.let { IdleWorkWatchdogStep.commandSink(it, recorded) } ?: recorded,
			snapshotSource = loop::latestDispatchLoopSnapshot,
			commitObserver = { commits += it.result },
			routed = pipeline,
			routeTable = RouteTable.EMPTY
		)

	/** Runs the script to its end. */
	fun run(): ApprovalScriptRun {
		context.getInOuts()
		context.setMainProcess(loop)
		context.onRunAccountingEvent {
			if (it is RunAccountingEvent.RefusedEntryWaitStarted) waitsStarted += letterOf(it.trainId)
		}
		loop.controlStepListener = ControlStepListener { step() }
		context.run()
		check(nextStep == script.size) { "three trains were never queued" }
		return this
	}

	/** The V1 cycle message, after step [step], of an observation that lists the trains of [queued] as queued. */
	fun v1Message(
		step: Int,
		queued: String = ""
	): String {
		val feed = AppliedOutcomeChannel()
		outcomes[step].forEach(feed::publish)
		val observation =
			DispatchObservation(
				snapshot = SimulationSnapshot.EMPTY,
				unapprovedTrains = queued.map { QueuedTrainObservation(names.getValue(it), "B", "A") }
			)
		val message =
			CycleMessageRenderer(outcomeFeed = feed, stationCapacity = CAPACITY, toolSurface = ToolSurface.V1)
				.render(observation, null)
		return names.entries.fold(message) { text, (letter, name) ->
			text.replace("\"$name\"", "\"$letter\"").replace("$name ", "$letter ")
		}
	}

	private fun step() {
		if (names.isEmpty()) {
			val queued = loop.getLatestObservation().queuedTrains.map { it.trainId }
			if (queued.size < QUEUED_LETTERS.length) return
			val unknown = script.joinToString("").filter { it !in QUEUED_LETTERS }
			names = QUEUED_LETTERS.toList().zip(queued).toMap() + unknown.associateWith { "no-$it" }
		}
		if (idleWatchdog?.atControlStep(Process.time(), loop.hasActionableWork(), manualMode = false) == true) {
			idleFiredAfterSteps = nextStep
		}
		if (nextStep == script.size) {
			approvedAtEnd = loop.getApprovedTrains().map { letterOf(it.name) }
			context.stop()
			return
		}
		post(script[nextStep].map { names.getValue(it) })
		applier.onControlStep()
		outcomes += channel.drainSince(0L)
		nextStep++
	}

	private fun post(trains: List<String>) {
		val routed = pipeline
		if (routed == null) {
			queue.postAll(trains.map { HighLevelCommand.ApproveTrain(it) }, ActionAuthor.LLM)
			return
		}
		val commands = trains.map { LowLevelCommand.AdmitTrain(it, ActionAuthor.LLM, 0L) }
		val shared = parentOf(trains.first())
		commands.forEach { command ->
			val parent = if (path == ApprovalPath.ROUTED_ONE_PARENT) shared else parentOf(command.train)
			routed.ledger.register(command, parent)
		}
		val tick = loop.latestDispatchLoopSnapshot().tick
		routed.queue.post(LowLevelBatch(nextStep.toLong(), tick, tick, commands))
	}

	private fun parentOf(train: String): RoutedDecision {
		val decision = HighLevelCommand.ApproveTrain(train)
		val call = CommandOutcomeText.v2CallOf(decision).takeIf { path == ApprovalPath.ROUTED_V2 }
		return RoutedDecision(
			decision,
			CommandCorrelationMap.CommandAndTick(CommandId(++ids), nextStep.toLong(), ActionAuthor.LLM),
			call
		)
	}

	private fun letterOf(train: String): Char = names.entries.single { it.value == train }.key

	private companion object {
		const val CAPACITY = 2
		const val QUEUED_LETTERS = "ABC"
		const val END_TIME = 600L
	}
}
