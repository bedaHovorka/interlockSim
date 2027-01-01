/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.acceptance

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.RailwayEvent
import cz.vutbr.fit.interlockSim.command.replay.RailwayEventKind
import cz.vutbr.fit.interlockSim.command.replay.RecordedCommand
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.command.replay.TrainExit
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandStreamRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.LlmCircuitBreaker
import cz.vutbr.fit.interlockSim.dispatcher.planner.RailwayOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.runSnapshot

/** Run JSONs as item 8 reads them: a clean wired run and the command streams that change its figures. */
object WiredRunFixtures {
	private const val STEP_SECONDS = 10.0
	const val END_TIME: Double = 600.0

	/** A run that passes item 8: natural end, no skipped offer, the breaker closed. */
	fun cleanSnapshot(
		runId: String,
		endCause: RunEndCause? = RunEndCause.NATURAL_COMPLETION
	): DispatcherRunSnapshot =
		runSnapshot(runId = runId, arm = DispatcherArm.LLM_TOOL_CALLING).copy(
			endCause = endCause,
			longestSkippedOfferStreakSimSeconds = 0.0,
			circuitBreakerState = LlmCircuitBreaker.State.CLOSED
		)

	/** The LLM went silent: a natural end with a skipped offer of 106 s, and no command since the first one. */
	fun lateSilentSnapshot(runId: String): DispatcherRunSnapshot =
		cleanSnapshot(runId).copy(
			longestSkippedOfferStreakSimSeconds = 106.0,
			railwayOutcome = RailwayOutcome(endTime = END_TIME, capacityShownToDispatcher = 2),
			commandStream = stream(listOf(setRoute(drainTick = 2)), trains = 2, entered = 1)
		)

	/** Item 8 railway review: a natural end with a 61 s skipped offer and an accepted hold. */
	fun railwayReviewSnapshot(runId: String): DispatcherRunSnapshot =
		cleanSnapshot(runId).copy(
			longestSkippedOfferStreakSimSeconds = 61.0,
			railwayOutcome = RailwayOutcome(endTime = END_TIME, capacityShownToDispatcher = 2),
			commandStream = stream(listOf(setRoute(drainTick = 2), holdTrain(drainTick = 3)), trains = 2, entered = 1)
		)

	/** Item 8 fail: a natural end with the circuit breaker open at the end. */
	fun breakerOpenSnapshot(runId: String): DispatcherRunSnapshot =
		cleanSnapshot(runId).copy(
			railwayOutcome = RailwayOutcome(endTime = END_TIME, capacityShownToDispatcher = 2),
			circuitBreakerState = LlmCircuitBreaker.State.OPEN
		)

	fun setRoute(
		drainTick: Long,
		result: String = "Reserved"
	): RecordedCommand =
		recorded(
			drainTick,
			HighLevelCommand.SetRoute("a", "B"),
			LowLevelCommand.SetRoute("a", "A", "B", null, null, author = ActionAuthor.LLM, parentSeq = 0),
			result
		)

	fun renewal(drainTick: Long): RecordedCommand =
		recorded(
			drainTick,
			HighLevelCommand.RenewRoute("r1"),
			LowLevelCommand.RenewRoute("r1", ActionAuthor.LLM, 0),
			"Done"
		)

	fun holdTrain(
		drainTick: Long,
		result: String = "Held"
	): RecordedCommand =
		recorded(
			drainTick,
			HighLevelCommand.HoldTrain("a", "b", "B"),
			LowLevelCommand.Hold("a", HoldRelease.OnRelease, ActionAuthor.LLM, 0),
			result
		)

	private fun recorded(
		drainTick: Long,
		parent: HighLevelCommand,
		command: LowLevelCommand,
		result: String
	) = RecordedCommand(
		seq = drainTick,
		cycleId = drainTick,
		observedTick = drainTick,
		snapshotTick = drainTick,
		drainTick = drainTick,
		author = ActionAuthor.LLM,
		parentSeq = 0,
		parent = parent,
		command = command,
		result = result
	)

	/** A stream of [trains] generated trains, [entered] of them admitted at 0 s, with the exits at [exitTimes]. */
	fun stream(
		commands: List<RecordedCommand>,
		trains: Int = 0,
		entered: Int = 0,
		exitTimes: List<Double> = emptyList()
	): CommandStreamRecord {
		val events =
			(1..entered).map { RailwayEvent(0.0, RailwayEventKind.ENTER, "T$it", "", "") } +
				exitTimes.mapIndexed { i, time -> RailwayEvent(time, RailwayEventKind.EXIT, "T${i + 1}", "B", "") }
		return CommandStreamRecord.of(
			CommandStreamRecording(
				header = ReplayHeader(1, "k", 0, 1.0, "hash", STEP_SECONDS, 1, "build", "jvm", null),
				requestedEndTime = END_TIME,
				trains = (1..trains).map { "train$it" },
				commands = commands,
				outcome =
					ReplayOutcome(
						events = events,
						figures = emptyMap(),
						exits = exitTimes.mapIndexed { i, time -> TrainExit("T${i + 1}", "B", time) },
						authorCounters = emptyMap()
					)
			)
		)
	}
}
