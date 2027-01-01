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
 * Pins what a user reads on the console of the `example` and `sim` modes (Issue #1990). Simulated times are cut to
 * one decimal, wall-clock figures are left out, and train numbers are counted from the first one of the output,
 * because the number counter lives as long as the JVM.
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

		val events = numberTrainsFromOne(lines.filter { it.startsWith("t=") }.map(::cutTime))
		assertThat(events).containsExactly(*EXAMPLE_EVENTS.trimIndent().lines().toTypedArray())
		assertThat(lines[events.size].replace(Regex("[0-9.]+s wall"), "Ns wall"))
			.isEqualTo("--- Simulation complete: 2 trains, 60.9s sim time, Ns wall ---")
		assertThat(lines[events.size + 1])
			.startsWith("Run record: CUTOFF_WITH_UNFINISHED_JOURNEYS at t=61.0 (end time reached): journeys 1, ")
		assertThat(lines[events.size + 2]).startsWith("Performance: wall ")
		assertThat(lines.size).isEqualTo(events.size + 3)
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	@DisplayName("sim of a layout file logs the train events of its run")
	fun simOutput(
		@TempDir runsRoot: Path
	) {
		val simulationLogger = LoggerFactory.getLogger("cz.vutbr.fit.interlockSim.simulation") as Logger
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val level = simulationLogger.level
		// The test configuration hides INFO; the shipped one prints these messages.
		simulationLogger.level = Level.INFO
		simulationLogger.addAppender(appender)
		val previousRunsRoot = System.setProperty(RUNS_ROOT_PROPERTY, runsRoot.toString())
		try {
			get<Main>().loadSim(arrayOf("sim", LAYOUT))
		} finally {
			simulationLogger.detachAppender(appender)
			simulationLogger.level = level
			if (previousRunsRoot == null) {
				System.clearProperty(RUNS_ROOT_PROPERTY)
			} else {
				System.setProperty(RUNS_ROOT_PROPERTY, previousRunsRoot)
			}
		}
		// The lines with a block's debug text are the periodic train telemetry, not events.
		val events =
			appender.list
				.map { it.formattedMessage }
				.filterNot { "DynamicTrackBlock[" in it }
				.take(SIM_EVENTS.trimIndent().lines().size)
				.map(::cutTime)

		assertThat(numberTrainsFromOne(events)).containsExactly(*SIM_EVENTS.trimIndent().lines().toTypedArray())
	}

	/** Cuts the first simulated time of [line] to one decimal, and any further decimals of a speed too. */
	private fun cutTime(line: String): String = line.replace(Regex("""(\d+\.\d)\d+"""), "$1")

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
		const val RUNS_ROOT_PROPERTY = "interlocksim.dispatcher.runsRoot"
		val OUTPUT_PREFIXES = listOf("t=", "--- ", "Run record: ", "Performance: ")

		const val EXAMPLE_EVENTS = """
			t=2.0  [TRAIN_APPROVED]  Train #1 train="Train #1" route=B->A
			t=2.0  [NODE_EVENTS]  Dynamic[B] waiting to free aPath
			t=2.0  [NODE_EVENTS]  Dynamic[B] Path reserved for Train #1
			t=3.0  [TRAIN_EVENTS]  Train #1 enter block kB
			t=10.9  [TRAIN_EVENTS]  Train #1 enter block vB-zB
			t=10.9  [TRAIN_EVENTS]  Train #1 enter block doB1-vB
			t=10.9  [TRAIN_EVENTS]  Train #1 enter block k1
			t=11.9  [TRAIN_EVENTS]  Train #1 leave block kB
			t=12.2  [TRAIN_EVENTS]  Train #1 leave block vB-zB
			t=12.5  [TRAIN_EVENTS]  Train #1 leave block doB1-vB
			t=16.3  [TRAIN_EVENTS]  Train #1 enter block doA1-vA
			t=16.3  [TRAIN_EVENTS]  Train #1 enter block vA-zA
			t=16.3  [TRAIN_EVENTS]  Train #1 enter block kA
			t=17.1  [TRAIN_EVENTS]  Train #1 leave block k1
			t=17.3  [TRAIN_EVENTS]  Train #1 leave block doA1-vA
			t=17.5  [TRAIN_EVENTS]  Train #1 leave block vA-zA
			t=22.0  [TRAIN_EVENTS]  Train #1 leave block kA
			t=22.0  [TRAIN_EVENTS]  Train #1 ends
			t=52.0  [TRAIN_APPROVED]  Train #2 train="Train #2" route=A->B
			t=52.0  [NODE_EVENTS]  Dynamic[A] waiting to free aPath
			t=52.0  [NODE_EVENTS]  Dynamic[A] Path reserved for Train #2
			t=53.0  [TRAIN_EVENTS]  Train #2 enter block kA
			t=60.9  [TRAIN_EVENTS]  Train #2 enter block vA-zA
			t=60.9  [TRAIN_EVENTS]  Train #2 enter block doA1-vA
			t=60.9  [TRAIN_EVENTS]  Train #2 enter block k1
			"""

		const val SIM_EVENTS = """
			0.0 Train #1 train="Train #1" route=B->A
			0.0 Dynamic[B] waiting to free aPath
			0.0 Dynamic[B] Path reserved for Train #1
			0.0 Train #1 in on warning 22.2
			1.0 Train #1 enter block B-zB
			17.8 Train #1 in on warning 24.0
			50.4 Train #2 train="Train #2" route=A->B
			50.4 Dynamic[A] waiting to free aPath
			50.4 Dynamic[A] Path reserved for Train #2
			50.4 Train #2 in on warning 22.2
			51.4 Train #2 enter block A-zA
			68.3 Train #2 in on warning 24.0
			"""
	}
}
