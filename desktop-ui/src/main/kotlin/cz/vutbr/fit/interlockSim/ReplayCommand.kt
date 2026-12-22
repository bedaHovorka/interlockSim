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

import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.HeaderMismatch
import cz.vutbr.fit.interlockSim.command.replay.RecordedCommand
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayVerdict
import cz.vutbr.fit.interlockSim.context.ContextCreationException
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.watchdog.ENGINE_STALLED_EXIT_CODE
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.CommandStreamCapture
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedReplayFeeder
import cz.vutbr.fit.interlockSim.dispatcher.routing.hasRoutedForm
import cz.vutbr.fit.interlockSim.exceptions.EngineStalledException
import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.file.Files
import java.nio.file.Path

/**
 * The `replay <run.json>` mode (Issue #1482): replays the command stream a run of an LLM example recorded in its run
 * JSON (`commandStream`, since schema 22; the running schema is `RunRecordJsonWriter.SCHEMA_VERSION`) with no
 * dispatcher thread and no routing thread, and compares the railway outcome byte for byte.
 *
 * The header is checked against the running build first ([ReplayHeader.firstMismatch], Issue #1575); a mismatch
 * refuses the replay and nothing is compared. The checked idle bound is the recording's one, not the running build's
 * (ruling F3 of Issue #1587): the replay runs with a stored bound as it stands, a `-D` or profile bound on the
 * running side does not take part, and only the absence of a stored bound is refused through the header — a stored
 * one that is not a positive finite number is already refused before [run] builds the running header from it, since
 * no run could have recorded one.
 *
 * A recording replays only on the platform and build that made it, and only of a run that reached its end time
 * or ended by the simulation's own rules ([REPLAYABLE_END_CAUSES]).
 * Exit codes: [EXIT_EQUAL], [EXIT_DIFFERENT], [EXIT_REFUSED], [EXIT_FAILED] (Issue #1576), and
 * [ENGINE_STALLED_EXIT_CODE] for a replay the run watchdog's engine-liveness trigger ended.
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
internal class ReplayCommand(
	private val registry: ExampleRegistry,
	private val contextFactory: SimulationContextFactory,
	private val runConfig: DispatcherRunConfig,
	/**
	 * Ends the process when the replay kernel does not return within the engine-liveness grace (Issue #1576
	 * review): the same convention as [Main.loadSim]'s parameter - `null` (the default, for in-process
	 * callers such as tests) never ends the process, only `main` passes [Main.PROCESS_EXIT], so a spinning
	 * kernel ends the CLI with [ENGINE_STALLED_EXIT_CODE] instead of hanging it.
	 */
	private val exitAction: ((Int) -> Unit)? = null
) {
	/** What a replay came to, with the process exit code of the `replay` mode. */
	data class Result(
		val message: String,
		val exitCode: Int,
		val verdict: ReplayVerdict? = null
	)

	/** Replays the run JSON at [runJson]. */
	fun run(runJson: Path): Result {
		val input =
			when (val read = read(runJson)) {
				is Read.Refused -> return read.result
				is Read.Accepted -> read
			}
		val recording = input.recording
		// Fix round 2 of #1587 (Copilot thread EL): the running header is built from the recorded bound below, so a
		// stored one that is not a usable idle bound is refused first; the idle bound a run can record is what
		// IdleWorkWatchdog.boundFor can arm, always positive and finite (its constructor refuses the rest).
		recording.header.idleBoundSimSeconds
			?.takeIf { !(it > 0.0 && it.isFinite()) }
			?.let { return idleBoundRefusal(it) }
		val running =
			// Issue #1587 (ruling F3): a replay takes the recorded idle bound; a -D or profile bound is ignored on replay.
			// A recording without one is still refused (the running side then names the configured bound).
			registry.runningReplayHeaderOf(
				input.example,
				recording.header.seed,
				recording.header.idleBoundSimSeconds ?: effectiveIdleBoundSimSeconds(runConfig)
			)
				?: return refused("'${input.example}' is not an LLM example")
		recording.header.firstMismatch(running)?.let { return Result(it.message, EXIT_REFUSED, ReplayVerdict.Refused(it)) }
		(earlyEndRefusal(input.endCause, recording) ?: dispatcherModeRefusal(recording))?.let { return refused(it) }

		val context =
			try {
				registry.replayContext(contextFactory, input.example, recording)
			} catch (e: ContextCreationException) {
				return refused("cannot build the replay of '${input.example}': ${e.message}")
			}
		armReplayHarness(context)
		return context.use { replayed(it, recording) }
	}

	/**
	 * Arms the replay run's engine-liveness watchdog the way [Main.armEngineWatchdog] arms `sim` and `example`
	 * (Issue #1576 review): the run watchdog settings of [runConfig] and [exitAction], which the guard calls with
	 * [ENGINE_STALLED_EXIT_CODE] when the cancelled kernel does not return within the grace period. Without it a
	 * spinning kernel hangs the CLI: the guard abandons the thread and `run()` never returns. The stall sink keeps
	 * its default: a replay has no dispatcher run to persist a stall report into.
	 */
	internal fun armReplayHarness(context: SimulationContext) {
		val harnessed = context as? DefaultSimulationContext ?: return
		harnessed.runHarnessSettings =
			harnessed.runHarnessSettings.copy(watchdog = runConfig.watchdogSettings(), exitAction = exitAction)
	}

	/** Runs the replay [context] of [recording] and compares what it gave. */
	private fun replayed(
		context: SimulationContext,
		recording: CommandStreamRecording
	): Result {
		try {
			context.run()
		} catch (e: EngineStalledException) {
			// Issue #1576: a replay runs under the run watchdog; a stalled replay exits as every stalled run does.
			return Result("Replay stalled: ${e.message}", ENGINE_STALLED_EXIT_CODE)
		} catch (e: Exception) {
			// A replayable run may have ended the same way (a process failure, the engine's retry bound,
			// the idle watchdog); the run record still tells, and the comparison judges it.
			logger.warn(e) { "The replayed run ended with ${e::class.simpleName}: ${e.message}" }
		}
		val scope = context.scope
		val capture = checkNotNull(scope.publishedOrNull<CommandStreamCapture>()) { "The replay has no capture" }
		val feeder = checkNotNull(scope.publishedOrNull<RoutedReplayFeeder>()) { "The replay has no feeder" }
		// Fix round 2 (N3): a replay that delivered no run end has nothing to compare.
		val replayedRun =
			capture.latestRun() ?: return refused("the replayed run delivered no run end; nothing was compared")
		val record = context.getMetricsServices().getMetricsCollectionService().runRecord()
		val verdict = ReplayVerdict.of(recording.outcome, replayedRun.recording(record).outcome, feeder.failure)
		if (verdict is ReplayVerdict.Equal) return Result(verdict.message, EXIT_EQUAL, verdict)
		if (verdict is ReplayVerdict.Failed) {
			return Result(differentMessage(verdict.message, recording.header.build), EXIT_FAILED, verdict)
		}
		return Result(differentMessage(verdict.message, recording.header.build), EXIT_DIFFERENT, verdict)
	}

	/** What reading a run JSON for a replay came to. */
	private sealed interface Read {
		/** The run JSON holds a replayable recording of [example] that ended with [endCause]. */
		class Accepted(
			val example: String,
			val endCause: RunEndCause?,
			val recording: CommandStreamRecording
		) : Read

		/** The run JSON cannot be replayed: [result] says why. */
		class Refused(
			val result: Result
		) : Read
	}

	/**
	 * The recording of the run JSON at [runJson], or the refusal of an unreadable file, of one with no command
	 * stream or no example, and of a stream whose stored values do not convert (Issue #1482, fix round 1, Copilot
	 * thread Asm31): an unknown command token, author or event kind, a truncated or overlong token list, a number
	 * that does not parse. Each is refused input, exit code 2, never an uncaught exception.
	 */
	private fun read(runJson: Path): Read {
		val snapshot =
			try {
				DefaultRunSnapshotStore.decode(Files.readString(runJson))
			} catch (e: Exception) {
				return Read.Refused(refused("cannot read the run JSON $runJson: ${e.message}"))
			}
		val stream =
			snapshot.commandStream
				?: return Read.Refused(
					refused(
						"the run JSON $runJson holds no command stream (schema ${snapshot.schemaVersion}, " +
							"arm ${snapshot.arm}); only a run of an LLM example at schema 22 or later records one"
					)
				)
		val example = snapshot.example ?: return Read.Refused(refused("the run JSON $runJson names no example"))
		val recording =
			try {
				stream.toRecording()
			} catch (e: IllegalArgumentException) {
				return Read.Refused(refused("the command stream of $runJson is corrupt: ${e.message}"))
			}
		// Issue #1735: a command of the emergency channel is put back on the replay arm's emergency queue at its recorded
		// drain tick (RoutedReplayFeeder). A record the replay can never feed - beyond the run's last control step, or,
		// as a corrupt recording, before the first - is refused here instead of silently dropping and ending in a vague
		// "Replay differs".
		recording.unfeedableEmergencyCommand()?.let { (record, where) ->
			return Read.Refused(
				refused(
					"the recorded emergency command ${record.seq} (${record.command}) was drained at tick " +
						"${record.drainTick}, $where, so this replay cannot feed it"
				)
			)
		}
		// Fix round 2 (M4): a parent the routed replay cannot feed is refused here. Issue #1588: the feeder's own
		// predicate, so a V2 parent it carries out (set_route, cancel_route by id, renew_route) is replayed too.
		// An emergency command is no routed parent (it is not translated again), so it is not judged here.
		recording.commands.firstOrNull { it.emergencyPostedTick == null && it.parent?.hasRoutedForm() != true }?.let {
			return Read.Refused(
				refused("the recorded command ${it.seq} has the parent ${it.parent}, which has no decision form")
			)
		}
		return Read.Accepted(example, snapshot.endCause, recording)
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/** The replay gave the recorded railway outcome. */
		const val EXIT_EQUAL: Int = 0

		/** The replay gave another railway outcome. */
		const val EXIT_DIFFERENT: Int = 1

		/**
		 * Nothing was replayed: bad arguments, an unreadable file, no stream, a corrupt stream, a header mismatch
		 * (build, platform, schema, kDisco, seed, `DT_MAX`, network file, control step, K, idle bound), a run that
		 * ended early, a recorded emergency command this replay cannot feed (drained beyond the run's last control step
		 * or before the first one), a run whose dispatcher mode left AUTO, or a replay that delivered no run end.
		 */
		const val EXIT_REFUSED: Int = 2

		/**
		 * The replay could not go on ([ReplayVerdict.Failed], Issue #1576): a recorded snapshot was not kept, for
		 * example once the replay's tick schedule diverged from the recording; nothing was compared. (A drained
		 * command with no routed form is refused earlier by [read], at 2, before any replay starts.)
		 * Not 3, which is [ENGINE_STALLED_EXIT_CODE]: a replay runs under the run watchdog, and a stalled replay
		 * exits with that code, also when the cancelled kernel never returns (the guard's exit action ends the
		 * process).
		 */
		const val EXIT_FAILED: Int = 4

		/** The usage line of the mode. */
		const val USAGE: String =
			"replay <run.json> - Replay the command stream of an LLM run and compare its railway outcome"

		/**
		 * The end causes of a run a replay can reproduce (Issue #1482, fix round 1): the run reached its end time
		 * ([RunEndCause.NATURAL_COMPLETION], [RunEndCause.STARVED]), or it ended early for a reason the simulation
		 * itself decides in simulated time, so the replay, run to the same end time, ends the same way: its event
		 * queue drained ([RunEndCause.TERMINATED_EARLY]), a process failed ([RunEndCause.PROCESS_FAILED]), the
		 * kernel's integration retry bound ([RunEndCause.ENGINE_RETRY_BOUND]), the idle-work watchdog, which counts
		 * simulated seconds and is wired into the replay too ([RunEndCause.DISPATCHER_IDLE]).
		 *
		 * Every other cause stopped the run from outside the simulation, at a time no replay can know: a manual
		 * stop, a wall-clock kill, a crash, the engine-liveness watchdog (wall time), the dispatcher failure bound
		 * ([RunEndCause.DISPATCHER_FAILURE_BOUND], Issue #1585: failures of the dispatcher and routing threads, which a
		 * replay does not run). A recording of such a run is refused.
		 */
		val REPLAYABLE_END_CAUSES: Set<RunEndCause> =
			setOf(
				RunEndCause.NATURAL_COMPLETION,
				RunEndCause.STARVED,
				RunEndCause.TERMINATED_EARLY,
				RunEndCause.PROCESS_FAILED,
				RunEndCause.ENGINE_RETRY_BOUND,
				RunEndCause.DISPATCHER_IDLE
			)

		/**
		 * Why the recording of a run that ended with [endCause] cannot be replayed, or `null` when it can
		 * ([REPLAYABLE_END_CAUSES]). A replay runs to the run's requested end time, so a run stopped from outside
		 * before it never replays equal (Issue #1482, fix round 1).
		 */
		fun earlyEndRefusal(
			endCause: RunEndCause?,
			recording: CommandStreamRecording
		): String? {
			if (endCause in REPLAYABLE_END_CAUSES) return null
			val at = recording.outcome.figures["endTime"]?.let { "t=$it" } ?: "an unrecorded time"
			return "the run ended early (${endCause ?: "no end cause recorded"}) at $at; replay is defined only for " +
				"a run that reached its end time or ended by the simulation's own rules"
		}

		/**
		 * Why [recording] cannot be replayed for its dispatcher mode, or `null` when it can (Issue #1482, fix round 2): a
		 * replay runs in AUTO with no approver, so a run in which the mode left AUTO (an operator switched to MANUAL or
		 * SEMI_AUTO, where a prompt can be rejected) would replay "different"; a recording that does not say is
		 * refused as unrecorded.
		 */
		fun dispatcherModeRefusal(recording: CommandStreamRecording): String? =
			when (recording.dispatcherModeAlwaysAuto) {
				true -> null
				false ->
					"the dispatcher mode left AUTO during the run (an operator switched to MANUAL or SEMI_AUTO); " +
						"a replay runs in AUTO with no approver"
				null -> "the recording does not say whether the dispatcher mode stayed AUTO (unrecorded)"
			}

		/**
		 * The message of a "different" verdict: [verdictMessage], plus [ReplayHeader.UNPINNED_BUILD_CAVEAT] on a line of
		 * its own when [build] is not pinned ([ReplayHeader.isPinnedBuild]), as then the difference may come from
		 * different code (Issue #1482, fix round 2).
		 */
		fun differentMessage(
			verdictMessage: String,
			build: String
		): String =
			if (ReplayHeader.isPinnedBuild(build)) verdictMessage else "$verdictMessage\n${ReplayHeader.UNPINNED_BUILD_CAVEAT}"

		/**
		 * The first emergency record this replay cannot feed, with the window clause: a drain tick after the run's last
		 * control step, or - a corrupt recording - before the first one. Tick k fires at t = (k - 1) * step (the first
		 * control step is at t = 0, and one fires at t == endTime: endTime 20 gives 11 steps, pinned by
		 * `ShuntingLoopControlPeriodTest`), so a tick is late when (k - 1) * step > endTime.
		 */
		private fun CommandStreamRecording.unfeedableEmergencyCommand(): Pair<RecordedCommand, String>? =
			commands.firstNotNullOfOrNull { record ->
				if (!record.isEmergency) {
					null
				} else {
					when {
						(record.drainTick - 1) * header.controlStepSimSeconds > requestedEndTime ->
							record to "after the last control step of the run (end time $requestedEndTime)"
						record.drainTick < 1 -> record to "before the first control step"
						else -> null
					}
				}
			}

		private fun refused(reason: String): Result = Result("Replay refused: $reason", EXIT_REFUSED)

		/**
		 * The refusal of a recording whose stored [ReplayHeader.idleBoundSimSeconds] is not a positive finite number
		 * (fix round 2 of Issue #1587, Copilot thread EL): the replay runs with a stored bound as it stands (ruling
		 * F3), so the stored value must be a bound a run could have been armed with — and the running build's always is,
		 * whatever its configured and dwell terms are, which is what the mismatch's running cell says. Same
		 * [HeaderMismatch] verdict and field shape as every other refusal from a header field
		 * ([ReplayHeader.firstMismatch]).
		 */
		private fun idleBoundRefusal(recorded: Double): Result {
			val mismatch =
				HeaderMismatch(
					ReplayHeader.FIELD_IDLE_BOUND,
					recorded = recorded.toString(),
					running = "a positive finite idle bound"
				)
			return Result(mismatch.message, EXIT_REFUSED, ReplayVerdict.Refused(mismatch))
		}
	}
}
