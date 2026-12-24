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

import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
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
			.map { AcceptanceRules.WiredRun(it.runId, it.endCause?.name, it.ollamaReplyStats?.contextShiftCalls) }
	}
}
