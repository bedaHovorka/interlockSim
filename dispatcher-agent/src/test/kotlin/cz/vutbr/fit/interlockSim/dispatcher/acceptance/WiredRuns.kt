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

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.replay.RailwayEventKind
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.sweep.SweepAxes
import cz.vutbr.fit.interlockSim.dispatcher.sweep.SweepGrid
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Runs one `aiSweep` grid into an output folder and returns its exit code; scripted in the CI self-check. */
fun interface WiredRunner {
	fun run(
		grid: File,
		out: File
	): Int
}

/**
 * Runs `java -ea -jar <jar> aiSweep --grid <grid> --out <out>` (Issue #1631 item 8): the wired runs are an `aiSweep`
 * grid over the profile and tool-mode axes, with no new `Main` mode and no new example. Its output goes to [log].
 */
class JarWiredRunner(
	private val jar: File,
	private val log: File
) : WiredRunner {
	override fun run(
		grid: File,
		out: File
	): Int =
		try {
			val java = File(System.getProperty("java.home"), "bin/java").path
			val process =
				ProcessBuilder(java, "-ea", "-jar", jar.path, "aiSweep", "--grid", grid.path, "--out", out.path)
					.redirectErrorStream(true)
					.redirectOutput(ProcessBuilder.Redirect.appendTo(log))
					.start()
			process.waitFor(Long.MAX_VALUE, TimeUnit.SECONDS)
			process.exitValue()
		} catch (e: IOException) {
			log.appendText("cannot start aiSweep: ${e.message}\n")
			-1
		}
}

/**
 * The wired runs of item 8 (Issue #1631): one `aiSweep` campaign grid per cell on the cell's station (never a #1489
 * example: the freeze rule of #1593), with the cell's profile and tool mode as axes, the station's traffic seeds, the
 * run file's history length, the cell's prompt-variant override (the one a campaign grid allows, R47) and, in the
 * JSON-plan mode, the sampling seeds. A `num_ctx` override of the cell is not an `aiSweep` axis: the wired runs of that
 * profile run at its shipped `num_ctx` (PR 2 of #1737 ships the accepted value). `aiSweep` resumes by run id, so a
 * restarted harness continues the grid.
 */
object WiredRuns {
	private val json = Json { encodeDefaults = true }

	/** The grid of [cell]. */
	fun gridOf(
		run: AcceptanceRunFile,
		cell: AcceptanceCell
	): SweepGrid =
		SweepGrid(
			endTimeSeconds = run.wiredEndTimeSeconds,
			repeat = run.wiredRepeat,
			perRunTimeoutSeconds = run.wiredPerRunTimeoutSeconds,
			axes =
				SweepAxes(
					example = listOf(cell.station),
					promptVariant =
						listOf(
							cell.override.promptVariant
								?.name
								.orEmpty()
						),
					profile = listOf(cell.profile),
					toolMode = listOf(cell.toolMode.name),
					historyN = listOf(run.historyN),
					llmSeed = if (cell.toolMode == ToolMode.JSON_PLAN) run.samplingSeeds else listOf(null),
					trafficSeed = run.trafficSeedsOf(cell.station)
				),
			campaign = true
		)

	/** Writes the grid of [cell] to [file]. */
	fun write(
		grid: SweepGrid,
		file: File
	) {
		file.parentFile.mkdirs()
		file.writeText(json.encodeToString(SweepGrid.serializer(), grid))
	}

	/** The file in a cell folder that lists the exit code of each `aiSweep` invocation of its grid, one per line. */
	const val EXITS_FILE: String = "wired-exits.txt"

	/** Appends [exit] to the exit codes of the cell folder [cellFolder]. */
	fun recordExit(
		cellFolder: File,
		exit: Int
	) = cellFolder.resolve(EXITS_FILE).appendText("$exit\n")

	/** The exit codes recorded in the cell folder [cellFolder], in order. */
	fun exitsOf(cellFolder: File): List<Int> =
		cellFolder
			.resolve(EXITS_FILE)
			.takeIf { it.exists() }
			?.readLines()
			?.mapNotNull { it.trim().toIntOrNull() }
			.orEmpty()

	/**
	 * Moves the run JSON of [runId] out of [out] into [aside], so a rerun of the grid (`aiSweep` resumes by run id)
	 * runs it again; `false` when no file of it was found.
	 */
	fun moveAside(
		out: File,
		runId: String,
		aside: File
	): Boolean {
		val files = out.walkTopDown().filter { it.isFile && it.name.endsWith("-$runId.json") }.toList()
		aside.mkdirs()
		files.forEach { it.renameTo(aside.resolve("${System.nanoTime()}-${it.name}")) }
		return files.isNotEmpty()
	}

	/** The runs of [grid] found under [out], as item 8 reads them; a run that left no JSON is absent. */
	fun read(
		grid: SweepGrid,
		out: File
	): List<AcceptanceRules.WiredRun> {
		val ids = grid.expand().map { it.runId }.toSet()
		val snapshots = if (out.exists()) DefaultRunSnapshotStore(out.toPath()).readAll(out.toPath()) else emptyList()
		return snapshots
			.filter { it.runId in ids }
			.sortedBy { it.runId }
			.map(::wiredRunOf)
	}

	/**
	 * The figures of item 8 of one run JSON. The quiet times need the command stream and the end time; the queued
	 * figures also the capacity shown. A value whose source the file lacks stays `null`.
	 */
	private fun wiredRunOf(snapshot: DispatcherRunSnapshot): AcceptanceRules.WiredRun {
		val stream = snapshot.commandStream?.toRecording()
		val accepted = stream?.commands?.filter { it.result in ACCEPTED_RESULTS }
		val endTime = snapshot.railwayOutcome.endTime
		// A renewal keeps a route that stands; it moves nothing, so it does not end a quiet time.
		val lastCommand =
			accepted
				?.filterNot { it.command is LowLevelCommand.RenewRoute }
				?.maxOfOrNull { stream.drainSimTime(it) }
				?: 0.0
		var queuedTrainCouldEnter: Boolean? = null
		var queuedQuiet: Double? = null
		val capacity = snapshot.railwayOutcome.capacityShownToDispatcher
		if (stream != null && endTime != null && capacity != null) {
			val entered = stream.outcome.events.count { it.kind == RailwayEventKind.ENTER }
			val present = entered - stream.outcome.exits.size
			val waits = stream.trains.size > entered && present < capacity
			queuedTrainCouldEnter = waits
			if (waits) {
				queuedQuiet = endTime - maxOf(lastCommand, stream.outcome.exits.maxOfOrNull { it.simTime } ?: 0.0)
			}
		}
		return AcceptanceRules.WiredRun(
			runId = snapshot.runId,
			endCause = snapshot.endCause?.name,
			contextShiftCalls = snapshot.ollamaReplyStats?.contextShiftCalls,
			longestSkippedOfferStreakSimSeconds = snapshot.longestSkippedOfferStreakSimSeconds,
			holdTrainAccepted = accepted?.any { it.parent is HighLevelCommand.HoldTrain },
			circuitBreakerState = snapshot.circuitBreakerState?.name,
			quietSeconds = if (stream != null && endTime != null) endTime - lastCommand else null,
			queuedTrainCouldEnter = queuedTrainCouldEnter,
			queuedQuietSeconds = queuedQuiet
		)
	}

	/** The result words of a command that was carried out (`RailwayEventLog.successOf`); a renewal's is `Done`. */
	private val ACCEPTED_RESULTS: Set<String> =
		setOf("Admitted", "Done", "Held", "NOTHING_RELEASED", "RELEASED", "Reserved")
}
