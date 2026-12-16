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

import cz.vutbr.fit.interlockSim.ExampleNames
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
 * The wired runs of item 8 (Issue #1631): one `aiSweep` campaign grid per cell on `cervenyUjezdAI` (never a #1489
 * example: the freeze rule of #1593), with the cell's profile and tool mode as axes, the run file's traffic seeds and,
 * in the JSON-plan mode, its sampling seeds. `aiSweep` resumes by run id, so a restarted harness continues the grid.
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
					example = listOf(ExampleNames.CERVENY_UJEZD_AI),
					profile = listOf(cell.profile),
					toolMode = listOf(cell.toolMode.name),
					llmSeed = if (cell.toolMode == ToolMode.JSON_PLAN) run.samplingSeeds else listOf(null),
					trafficSeed = run.trafficSeeds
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
