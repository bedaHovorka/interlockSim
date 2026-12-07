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
import cz.vutbr.fit.interlockSim.command.replay.ReplayVerdict
import cz.vutbr.fit.interlockSim.context.ContextCreationException
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.CommandStreamCapture
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedReplayFeeder
import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.file.Files
import java.nio.file.Path

/**
 * The `replay <run.json>` mode (Issue #1482): replays the command stream a run of an LLM example recorded in its run
 * JSON (schema 22, `commandStream`) with no dispatcher thread and no routing thread, and compares the railway outcome
 * byte for byte. The header is checked against the running build first (the build and the platform included); a
 * mismatch refuses the replay and nothing is compared. A recording replays only on the platform and build that made
 * it, and only of a run that reached its end time or ended by the simulation's own rules ([REPLAYABLE_END_CAUSES]).
 * Exit codes: [EXIT_EQUAL], [EXIT_DIFFERENT], [EXIT_REFUSED].
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
internal class ReplayCommand(
	private val registry: ExampleRegistry,
	private val contextFactory: SimulationContextFactory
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
		val running =
			registry.runningReplayHeaderOf(input.example, recording.header.seed)
				?: return refused("'${input.example}' is not an LLM example")
		recording.header.firstMismatch(running)?.let { return Result(it.message, EXIT_REFUSED, ReplayVerdict.Refused(it)) }
		earlyEndRefusal(input.endCause, recording)?.let { return refused(it) }

		val context =
			try {
				registry.replayContext(contextFactory, input.example, recording)
			} catch (e: ContextCreationException) {
				return refused("cannot build the replay of '${input.example}': ${e.message}")
			}
		val verdict =
			context.use {
				try {
					it.run()
				} catch (e: Exception) {
					// A replayable run may have ended the same way (a process failure, the engine's retry bound,
					// the idle watchdog); the run record still tells, and the comparison judges it.
					logger.warn(e) { "The replayed run ended with ${e::class.simpleName}: ${e.message}" }
				}
				val capture = checkNotNull(it.scope.publishedOrNull<CommandStreamCapture>()) { "The replay has no capture" }
				val feeder = checkNotNull(it.scope.publishedOrNull<RoutedReplayFeeder>()) { "The replay has no feeder" }
				val record = it.getMetricsServices().getMetricsCollectionService().runRecord()
				ReplayVerdict.of(recording.outcome, capture.recording(record).outcome, feeder.failure)
			}
		return Result(verdict.message, if (verdict is ReplayVerdict.Equal) EXIT_EQUAL else EXIT_DIFFERENT, verdict)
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
		return Read.Accepted(example, snapshot.endCause, recording)
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/** The replay gave the recorded railway outcome. */
		const val EXIT_EQUAL: Int = 0

		/** The replay gave another railway outcome, or could not go on (a recorded snapshot was not kept). */
		const val EXIT_DIFFERENT: Int = 1

		/**
		 * Nothing was replayed: bad arguments, an unreadable file, no stream, a corrupt stream, a header mismatch
		 * (build, platform, schema, kDisco, seed, `DT_MAX`, network file, control step, K), or a run that ended early.
		 */
		const val EXIT_REFUSED: Int = 2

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
		 * stop, a wall-clock kill, a crash, the engine-liveness watchdog (wall time). A recording of such a run is
		 * refused.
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

		private fun refused(reason: String): Result = Result("Replay refused: $reason", EXIT_REFUSED)
	}
}
