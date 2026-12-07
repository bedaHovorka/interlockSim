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

import cz.vutbr.fit.interlockSim.command.replay.ReplayVerdict
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.CommandStreamCapture
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedReplayFeeder
import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.file.Files
import java.nio.file.Path

/**
 * The `replay <run.json>` mode (Issue #1482): replays the command stream a run of an LLM example recorded in its run
 * JSON (schema 22, `commandStream`) with no dispatcher thread and no routing thread, and compares the railway outcome
 * byte for byte. The header is checked against the running build first; a mismatch refuses the replay and nothing
 * is compared. A recording replays on the platform and build that made it.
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
		val snapshot =
			try {
				DefaultRunSnapshotStore.decode(Files.readString(runJson))
			} catch (e: Exception) {
				return Result("Replay refused: cannot read the run JSON $runJson: ${e.message}", EXIT_REFUSED)
			}
		val stream =
			snapshot.commandStream
				?: return Result(
					"Replay refused: the run JSON $runJson holds no command stream (schema ${snapshot.schemaVersion}, " +
						"arm ${snapshot.arm}); only a run of an LLM example at schema 22 or later records one",
					EXIT_REFUSED
				)
		val example =
			snapshot.example ?: return Result("Replay refused: the run JSON $runJson names no example", EXIT_REFUSED)
		val recording = stream.toRecording()
		val running =
			registry.runningReplayHeaderOf(example, recording.header.seed)
				?: return Result("Replay refused: '$example' is not an LLM example", EXIT_REFUSED)
		recording.header.firstMismatch(running)?.let { return Result(it.message, EXIT_REFUSED, ReplayVerdict.Refused(it)) }

		val context = registry.replayContext(contextFactory, example, recording)
		val verdict =
			context.use {
				try {
					it.run()
				} catch (e: Exception) {
					// The recorded run may have ended the same way (a watchdog stop, a process failure); the run
					// record still tells, and the comparison judges it.
					logger.warn(e) { "The replayed run ended with ${e::class.simpleName}: ${e.message}" }
				}
				val capture = checkNotNull(it.scope.publishedOrNull<CommandStreamCapture>()) { "The replay has no capture" }
				val feeder = checkNotNull(it.scope.publishedOrNull<RoutedReplayFeeder>()) { "The replay has no feeder" }
				val record = it.getMetricsServices().getMetricsCollectionService().runRecord()
				ReplayVerdict.of(recording.outcome, capture.recording(record).outcome, feeder.failure)
			}
		return Result(verdict.message, if (verdict is ReplayVerdict.Equal) EXIT_EQUAL else EXIT_DIFFERENT, verdict)
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/** The replay gave the recorded railway outcome. */
		const val EXIT_EQUAL: Int = 0

		/** The replay gave another railway outcome, or could not go on. */
		const val EXIT_DIFFERENT: Int = 1

		/** Nothing was replayed: bad arguments, an unreadable file, no stream, or a header mismatch. */
		const val EXIT_REFUSED: Int = 2

		/** The usage line of the mode. */
		const val USAGE: String =
			"replay <run.json> - Replay the command stream of an LLM run and compare its railway outcome"
	}
}
