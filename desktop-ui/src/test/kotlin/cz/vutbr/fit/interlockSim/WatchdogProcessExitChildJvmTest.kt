/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.context.watchdog.ENGINE_STALLED_EXIT_CODE
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The one real process-exit test of the run watchdog's engine-liveness trigger (Issue #1485; ADR part 1 §7, QA 5):
 * a process body that spins without suspending cannot be stopped from inside the process, so the watchdog cancels
 * the run, waits out the grace period, writes the minimal run JSON and ends the process with exit code 3.
 *
 * The run happens in a forked child JVM ([WatchdogSpinChildMain], this test JVM's java binary and classpath, as the
 * `aiSweep` driver forks its children), with a 1 s floor, no allowance per simulated second and a 1 s grace period.
 * It asserts only the exit code and the end cause of the run JSON, never a duration.
 */
@Tag("integration-test")
@DisplayName("Run watchdog: a spinning run ends its process with exit code 3 and a minimal run JSON (Issue #1485)")
class WatchdogProcessExitChildJvmTest {
	@Test
	@Timeout(value = CHILD_TIMEOUT_SECONDS + 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `a spinning run exits 3 and leaves a run JSON with the end cause ENGINE_STALLED`(
		@TempDir dir: Path
	) {
		val runsRoot = dir.resolve("runs")
		val log = dir.resolve("child.log")
		val command =
			listOf(
				javaBinary(),
				"-cp",
				System.getProperty("java.class.path"),
				"-D${DispatcherRunConfig.PROP_RUNS_ROOT}=$runsRoot",
				"-D${DispatcherRunConfig.PROP_RUN_ID}=$RUN_ID",
				"-D${DispatcherRunConfig.PROP_WATCHDOG_FLOOR_SECONDS}=1",
				"-D${DispatcherRunConfig.PROP_WATCHDOG_FLOOR_SECONDS_PER_SIM_SECOND}=0",
				"-D${DispatcherRunConfig.PROP_WATCHDOG_GRACE_SECONDS}=1",
				WatchdogSpinChildMain::class.java.name
			)

		val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start()
		val finished = process.waitFor(CHILD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
		if (!finished) {
			process.destroyForcibly()
			process.waitFor(DESTROY_GRACE_SECONDS, TimeUnit.SECONDS)
		}

		assertThat(finished, name = "child finished; log:\n${tail(log)}").isEqualTo(true)
		assertThat(process.exitValue(), name = "child exit code; log:\n${tail(log)}").isEqualTo(ENGINE_STALLED_EXIT_CODE)
		val snapshot = DefaultRunSnapshotStore(runsRoot).readAll(runsRoot).singleOrNull()
		assertThat(snapshot, name = "the one run JSON; log:\n${tail(log)}").isNotNull()
		val written = checkNotNull(snapshot)
		assertThat(written.runId).isEqualTo(RUN_ID)
		assertThat(written.endCause).isEqualTo(RunEndCause.ENGINE_STALLED)
		assertThat(written.countedAutomatics?.get(CountedAutomatic.WATCHDOG_STOP.name)).isEqualTo(1L)
	}

	private fun tail(log: Path): String =
		if (Files.exists(log)) Files.readAllLines(log).takeLast(LOG_TAIL_LINES).joinToString("\n") else "(no log)"

	private fun javaBinary(): String =
		ProcessHandle
			.current()
			.info()
			.command()
			.orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString())

	private companion object {
		const val RUN_ID = "watchdog-child"
		const val CHILD_TIMEOUT_SECONDS = 120L
		const val DESTROY_GRACE_SECONDS = 10L
		const val LOG_TAIL_LINES = 40
	}
}
