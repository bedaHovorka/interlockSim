/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1620): the P10 determinism gate on the routed pipeline.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSourceKind
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.PlannerCapabilities
import cz.vutbr.fit.interlockSim.dispatcher.planner.RailwayOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.dispatcher.testutil.finishScriptedRun
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.metrics.RunRecord
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.Path

/**
 * One run of the P10 determinism gate (Issue #1620, traffic-simulation-expert ruling of 2026-12-12): the #1479
 * scripted source in its rule-driven mode ([vyhybnaRuleScript], `vyhybna.xml`) on the dispatcher thread, through
 * the production routed pipeline (hand-off, routing thread, low-level queue, the applier's drain on the simulation
 * thread), paced by a [RoutedLockStep]. The run is recorded into a run recorder and written as run JSON; the result
 * holds the run JSON's command stream, as written, and its railway figures.
 *
 * Successor of `RuleBasedDispatcherDeterminismRunner`, which drove the same station through the retired
 * `DispatchTickLoop` under a two-thread lock-step barrier: this gate pins the determinism of the threaded path as the
 * LLM arm runs it today. The rule engine's own determinism stays pinned by the #895 bracket and
 * `ControlArmGoldenOutcomeTest`.
 *
 * The script is rule-driven, not the fixed list of [ScriptedPlannerScripts.shuntingLoopTwoTrains]: that list is
 * timed for the inline path (O = N = D), and on the routed path its tick-3 route arrives one drain later than it was
 * timed for. The rule asks again on every tick, so the routed path's lag is absorbed as in production.
 *
 * @since Issue #1620 (Goal 9B SP6.6)
 */
class RoutedScriptedDeterminismRunner(
	private val runs: RoutedReplayRuns = RoutedReplayRuns(endTime = END_TIME)
) {
	/**
	 * The figures one run is compared on.
	 *
	 * @property commandStream the `commandStream` object of the run JSON as written, train names replaced by
	 *   their generation ordinal (the process-wide train counter names the trains of each run differently)
	 * @property railway the run JSON's railway figures, as read back, without the two wall-clock measurements
	 *   (`wallSeconds`, `realTimeRatio`: how fast the host ran the run, never a railway value)
	 * @property snapshot the run JSON as read back, for the baseline's authorship and clean-run checks; never
	 *   compared between runs as a whole (it carries the run's wall-clock figures)
	 */
	data class RunResult(
		val commandStream: String,
		val railway: RailwayOutcome,
		val snapshot: DispatcherRunSnapshot
	)

	/** Runs the scripted source once and writes its run JSON under [dir]. */
	fun executeRun(dir: Path): RunResult {
		val scripted = vyhybnaRuleScript()
		val recorder =
			DefaultDispatcherRunRecorder("p10-${scripted.name}", DispatcherArm.LLM_TOOL_CALLING, PARAMETERS).also {
				it.recordCommandSource(CommandSource(CommandSourceKind.SCRIPTED, scripted.name))
			}
		var record: RunRecord? = null
		val recording =
			runs.record(
				recorder = recorder,
				planner = { loop -> scriptedPlanner(scripted, loop) },
				runRecordSink = { record = it },
				// The scripted twin of the LLM arm: its commands carry author LLM (CleanRunRule).
				plannerAuthor = ActionAuthor.LLM
			)
		val snapshot = recorder.finishScriptedRun(checkNotNull(record) { "The routed run ended without a run record" })
		val written = DefaultRunSnapshotStore(dir).write(snapshot)
		val json = Json.parseToJsonElement(String(Files.readAllBytes(written))).jsonObject
		val stream = checkNotNull(json["commandStream"] as? JsonObject) { "The run JSON has no command stream" }
		val loaded = DefaultRunSnapshotStore(dir).readAll(dir).single()
		return RunResult(
			commandStream =
				recording.trains.withIndex().fold(stream.toString()) { text, (index, train) ->
					text.replace("\"$train\"", "\"train#${index + 1}\"")
				},
			railway = loaded.railwayOutcome.copy(wallSeconds = null, realTimeRatio = null),
			snapshot = loaded
		)
	}

	/**
	 * The rule-driven script of the gate: every tick, [RuleBasedDispatcher] on the tick's snapshot alone (FIFO
	 * admission up to the station's capacity, the next section for each train at a signal), written as V1 commands.
	 */
	private fun vyhybnaRuleScript(): ScriptedPlanner {
		val rule = RuleBasedDispatcher(RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS)
		return ScriptedPlanner.ruleDriven(SCRIPT_NAME) { observation, _ ->
			rule.decide(observation.toDispatchObservation()).filterNot { it is HighLevelCommand.NoOp }
		}
	}

	private fun DispatchLoopSnapshot.toDispatchObservation(): DispatchObservation =
		DispatchObservation(
			snapshot = snapshot,
			unapprovedTrains = queuedTrains,
			innerBlockInputs = innerBlockInputs,
			outerBlockInputs = outerBlockInputs
		)

	/** [scripted] as the dispatcher thread's planner: called with [loop]'s latest snapshot, its commands handed over. */
	private fun scriptedPlanner(
		scripted: ScriptedPlanner,
		loop: ShuntingLoop
	): DispatcherPlanner =
		object : DispatcherPlanner {
			override val capabilities =
				PlannerCapabilities(
					name = "Scripted",
					isAsynchronous = false,
					maxSpeedMultiplier = PlannerCapabilities.UNRESTRICTED
				)

			// RoutedLockStep parks the sim thread in step() for this whole cycle: the latest snapshot is its tick.
			override suspend fun plan(observation: DispatchObservation): List<DispatchDecision> =
				scripted.commandsAt(loop.latestDispatchLoopSnapshot()).mapNotNull { it.toDispatchDecision() }
		}

	private companion object {
		const val SCRIPT_NAME = "vyhybna-p10-rule"

		/** The run length of the retired gate (300 simulated seconds): long enough for two trains at once. */
		const val END_TIME = 300L

		val PARAMETERS =
			RunParameters(
				tickPeriodMs = 0L,
				historyN = 0,
				temperature = 0.0,
				maxActionsPerTick = Int.MAX_VALUE,
				model = "scripted:$SCRIPT_NAME",
				seed = null
			)
	}
}
