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

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * `aiSweep` with a grid that parses but that `SweepGridCheck` refuses (Issue #1636): the mode returns the documented
 * exit code 2 ("the grid file was rejected"), never a stack trace. A dry run, so nothing is forked.
 */
@DisplayName("#1636 — aiSweep exits 2 on a refused grid")
class MainRunAiSweepGridRefusalTest {
	@TempDir
	lateinit var dir: Path

	@Test
	fun `a grid whose cell names both a profile and a model exits 2 on a dry run`() {
		val grid = dir.resolve("grid.json")
		Files.writeString(
			grid,
			"""{"repeat": 1, "axes": {"profile": ["qwen25-7b-instruct"], "model": ["qwen2.5:7b"]}}"""
		)

		// Main resolves its collaborators lazily; the sweep mode needs none of them, only a started Koin.
		startKoin { }
		val exit =
			try {
				Main().runAiSweep(
					arrayOf("aiSweep", "--grid", grid.toString(), "--out", dir.resolve("out").toString(), "--dry-run")
				)
			} finally {
				stopKoin()
			}

		assertThat(exit).isEqualTo(2)
	}

	/**
	 * Issue #1633 thread 1: the driver loads the model profiles when it is built, a rule-only dry run included, so a
	 * profile set that does not load is a refused start (exit 2, one ERROR line), never a stack trace.
	 */
	@Test
	fun `a rule-only dry run with a profile set that does not load exits 2`() {
		val grid = dir.resolve("grid.json")
		Files.writeString(grid, """{"repeat": 1, "axes": {"example": ["${ExampleNames.SHUNTING_LOOP}"]}}""")
		val brokenProfiles = {
			DispatcherModelProfiles.load(ByteArrayInputStream("broken-key-without-a-dot=1".toByteArray()))
		}

		startKoin { }
		val exit =
			try {
				Main().runAiSweep(
					arrayOf("aiSweep", "--grid", grid.toString(), "--out", dir.resolve("out").toString(), "--dry-run"),
					profiles = brokenProfiles
				)
			} finally {
				stopKoin()
			}

		assertThat(exit).isEqualTo(2)
	}
}
