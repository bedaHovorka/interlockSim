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
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.startsWith
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.test.get
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Pins what a user reads on the console of the `example` and `sim` modes (Issue #1990): the texts, the train and
 * block names and the order of the lines. For `example` all lines of the output are pinned; for `sim` only the
 * first messages listed in `SIM_EVENTS`, without the periodic train telemetry. Simulated times read T, speeds V and wall-clock figures N, so a change
 * of physics does not move them. Train numbers are counted from the first one of the output, because the number
 * counter lives as long as the JVM.
 */
@DisplayName("Main: the console output of the example and sim modes")
class MainConsoleOutputTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	@DisplayName("example shuntingLoop 60 prints the train events, the summary, the run record and the performance row")
	fun exampleOutput() {
		val captured = ByteArrayOutputStream()
		val original = System.out
		System.setOut(PrintStream(captured, true, Charsets.UTF_8))
		try {
			get<Main>().runExample(arrayOf("example", ExampleNames.SHUNTING_LOOP, "60"))
		} finally {
			System.setOut(original)
		}
		// Log lines, which start with a time of day, are not part of this output.
		val lines =
			captured
				.toString(Charsets.UTF_8)
				.lines()
				.filter { line -> OUTPUT_PREFIXES.any { line.startsWith(it) } }

		val events = numberTrainsFromOne(lines.filter { it.startsWith("t=") }.map(::withoutTimes))
		assertThat(events).containsExactly(*EXAMPLE_EVENTS.trimIndent().lines().toTypedArray())
		assertThat(withoutTimes(lines[events.size]))
			.isEqualTo("--- Simulation complete: 2 trains, T sim time, N wall ---")
		assertThat(withoutTimes(lines[events.size + 1])).isEqualTo(RUN_RECORD)
		assertThat(lines[events.size + 2]).startsWith("Performance: wall ")
		assertThat(lines.size).isEqualTo(events.size + 3)
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	@DisplayName("sim of a layout file logs the first train events of its run")
	fun simOutput(
		@TempDir runsRoot: Path
	) {
		val simulationLogger = LoggerFactory.getLogger("cz.vutbr.fit.interlockSim.simulation") as Logger
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val level = simulationLogger.level
		// The test configuration hides INFO; the shipped one prints these messages.
		simulationLogger.level = Level.INFO
		simulationLogger.addAppender(appender)
		val previousRunsRoot = System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, runsRoot.toString())
		try {
			// No dispatcher extends a route in sim mode, so a train stalls and the run fails (Issue #1988).
			assertThat(get<Main>().loadSim(arrayOf("sim", LAYOUT))).isEqualTo(RunOutcome.TERMINATED_EARLY)
		} finally {
			simulationLogger.detachAppender(appender)
			simulationLogger.level = level
			if (previousRunsRoot == null) {
				System.clearProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
			} else {
				System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, previousRunsRoot)
			}
		}
		// The lines with a block's debug text are the periodic train telemetry, not events.
		val events =
			appender.list
				.map { it.formattedMessage }
				.filterNot { "DynamicTrackBlock[" in it }
				.take(SIM_EVENTS.trimIndent().lines().size)
				.map(::withoutTimes)

		assertThat(numberTrainsFromOne(events)).containsExactly(*SIM_EVENTS.trimIndent().lines().toTypedArray())
	}

	/** Puts T for each simulated time of [line], V for a speed and N for the wall time. */
	private fun withoutTimes(line: String): String =
		line
			.replace(Regex("""^(t=)?\d+\.\d+ """), "$1T ")
			.replace(Regex("""at t=[0-9.]+"""), "at t=T")
			.replace(Regex("""[0-9.]+s sim time"""), "T sim time")
			.replace(Regex("""[0-9.]+s wall"""), "N wall")
			.replace(Regex("""on warning [0-9.]+"""), "on warning V")

	private fun numberTrainsFromOne(lines: List<String>): List<String> {
		val numbers = mutableMapOf<String, Int>()
		return lines.map { line ->
			line.replace(Regex("""Train #(\d+)""")) { match ->
				"Train #${numbers.getOrPut(match.groupValues[1]) { numbers.size + 1 }}"
			}
		}
	}

	private companion object {
		const val LAYOUT = "src/main/resources/cz/vutbr/fit/interlockSim/resource/vyhybna.xml"
		val OUTPUT_PREFIXES = listOf("t=", "--- ", "Run record: ", "Performance: ")

		const val RUN_RECORD =
			"Run record: CUTOFF_WITH_UNFINISHED_JOURNEYS at t=T (end time reached): journeys 1, entered 2, exited 1, " +
				"wrong exits 0, unfinished 1, peak admitted 1, granted route requests 3, conflicts 0, " +
				"failed reservations 0 {}, unresolved at run end 0, entry failures 0 {}, stall none, " +
				"expiries holding 0 tail 0, sweeper releases stale 0 partial 0, capacity shown 2 of topology 2, " +
				"refused entries 0"

		const val EXAMPLE_EVENTS = """
			t=T  [TRAIN_APPROVED]  Train #1 train="Train #1" route=B->A
			t=T  [NODE_EVENTS]  Dynamic[B] waiting to free aPath
			t=T  [NODE_EVENTS]  Dynamic[B] Path reserved for Train #1
			t=T  [TRAIN_EVENTS]  Train #1 enter block kB
			t=T  [TRAIN_EVENTS]  Train #1 enter block vB-zB
			t=T  [TRAIN_EVENTS]  Train #1 enter block doB1-vB
			t=T  [TRAIN_EVENTS]  Train #1 enter block k1
			t=T  [TRAIN_EVENTS]  Train #1 leave block kB
			t=T  [TRAIN_EVENTS]  Train #1 leave block vB-zB
			t=T  [TRAIN_EVENTS]  Train #1 leave block doB1-vB
			t=T  [TRAIN_EVENTS]  Train #1 enter block doA1-vA
			t=T  [TRAIN_EVENTS]  Train #1 enter block vA-zA
			t=T  [TRAIN_EVENTS]  Train #1 enter block kA
			t=T  [TRAIN_EVENTS]  Train #1 leave block k1
			t=T  [TRAIN_EVENTS]  Train #1 leave block doA1-vA
			t=T  [TRAIN_EVENTS]  Train #1 leave block vA-zA
			t=T  [TRAIN_EVENTS]  Train #1 leave block kA
			t=T  [TRAIN_EVENTS]  Train #1 ends
			t=T  [TRAIN_APPROVED]  Train #2 train="Train #2" route=A->B
			t=T  [NODE_EVENTS]  Dynamic[A] waiting to free aPath
			t=T  [NODE_EVENTS]  Dynamic[A] Path reserved for Train #2
			t=T  [TRAIN_EVENTS]  Train #2 enter block kA
			t=T  [TRAIN_EVENTS]  Train #2 enter block vA-zA
			t=T  [TRAIN_EVENTS]  Train #2 enter block doA1-vA
			t=T  [TRAIN_EVENTS]  Train #2 enter block k1
			"""

		const val SIM_EVENTS = """
			T Train #1 train="Train #1" route=B->A
			T Dynamic[B] waiting to free aPath
			T Dynamic[B] Path reserved for Train #1
			T Train #1 in on warning V
			T Train #1 enter block B-zB
			T Train #1 in on warning V
			T Train #2 train="Train #2" route=A->B
			T Dynamic[A] waiting to free aPath
			T Dynamic[A] Path reserved for Train #2
			T Train #2 in on warning V
			T Train #2 enter block A-zA
			T Train #2 in on warning V
			"""
	}
}
