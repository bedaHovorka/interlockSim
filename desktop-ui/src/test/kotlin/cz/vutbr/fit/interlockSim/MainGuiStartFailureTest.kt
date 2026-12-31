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
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.gui.Frame
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.LayoutVariants
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.dsl.module
import org.slf4j.LoggerFactory
import java.awt.GraphicsEnvironment
import java.awt.HeadlessException
import java.io.File
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.test.assertFailsWith

/**
 * A GUI mode with a bad argument says what is wrong in one sentence and ends with exit code 2 (Issue #1963).
 *
 * Headless: [Frame] is a mock, and the dialog is replaced by a list.
 */
@DisplayName("A failed GUI start tells the user why (#1963)")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class MainGuiStartFailureTest : KoinTestBase() {
	private companion object {
		/** Below the working directory, as `Main.createContext` requires. */
		val DIRECTORY = File("build/tmp/mainGuiStartFailureTest")
		const val USAGE = "Usage: exampleGui <name> <endTime> [seed]"
		const val NO_DISPLAY = "Cannot open a window: no display is available."
	}

	private val frame = mockk<Frame>(relaxed = true)
	private val dialogs = mutableListOf<Pair<String, String>>()
	private val exitCodes = mutableListOf<Int>()
	private val log = ListAppender<ILoggingEvent>()
	private val rootLogger = LoggerFactory.getLogger("cz.vutbr.fit.interlockSim") as Logger
	private lateinit var main: Main

	override fun getTestModule(): Module = testModuleFull

	@BeforeEach
	fun prepare() {
		getKoin().loadModules(listOf(module { single<Frame> { frame } }), allowOverride = true)
		main = getKoin().get<Main>()
		main.showGuiStartFailure = { title, text -> dialogs += title to text }
		DIRECTORY.mkdirs()
		log.start()
		rootLogger.addAppender(log)
	}

	@AfterEach
	fun cleanUp() {
		rootLogger.detachAppender(log)
		DIRECTORY.deleteRecursively()
	}

	private fun brokenFile(): String = File(DIRECTORY, "broken.xml").apply { writeText("<net/>") }.path

	private fun missingFile(): String = File(DIRECTORY, "missing.xml").path

	/** One dialog, one line with the same text on the console, no stack trace there, exit code 2, and no window. */
	private fun assertFailure(
		title: String,
		vararg parts: String
	) {
		assertThat(exitCodes, name = "exit codes").containsExactly(GUI_START_FAILED_EXIT_CODE)
		assertThat(dialogs.map { it.first }, name = "dialog titles").containsExactly(title)
		parts.forEach { assertThat(dialogs.single().second, name = "dialog text").contains(it) }
		val shown = log.list.filter { it.level.isGreaterOrEqual(Level.INFO) }
		assertThat(shown.map { it.formattedMessage }, name = "console").containsExactly(dialogs.single().second)
		assertThat(shown.single().throwableProxy, name = "stack trace on the console").isNull()
		SwingUtilities.invokeAndWait {}
		verify(exactly = 0) { frame.isVisible = true }
	}

	@Test
	fun `edit with a file that is no layout names the file and the problem`() {
		main.loadGui(arrayOf("edit", brokenFile()), exitCodes::add)

		assertFailure("Cannot Open File", "broken.xml", "Attribute 'X' must appear on element 'net'")
	}

	@Test
	fun `edit with a missing file says that it does not exist`() {
		val level = rootLogger.level
		rootLogger.level = Level.DEBUG
		try {
			main.loadGui(arrayOf("edit", missingFile()), exitCodes::add)

			assertFailure("Cannot Open File", "missing.xml", "The file does not exist.")
			// Issue #1963: the stack trace goes to the debug level.
			val traces = log.list.filter { it.level == Level.DEBUG && it.formattedMessage == "GUI start failed" }
			assertThat(traces.single().throwableProxy, name = "stack trace at debug level").isNotNull()
		} finally {
			rootLogger.level = level
		}
	}

	@Test
	fun `simgui with a file that is no layout names the file and the problem`() {
		main.loadSimWithGui(arrayOf("simgui", brokenFile()), exitCodes::add)

		assertFailure("Cannot Open File", "broken.xml", "Attribute 'X' must appear on element 'net'")
	}

	@Test
	fun `simgui with a missing file says that it does not exist`() {
		main.loadSimWithGui(arrayOf("simgui", missingFile()), exitCodes::add)

		assertFailure("Cannot Open File", "missing.xml", "The file does not exist.")
	}

	@Test
	fun `exampleGui with a bad end time says what it must be and shows the usage`() {
		main.runExampleGui(arrayOf("exampleGui", ExampleNames.SHUNTING_LOOP, "abc"), exitCodes::add)

		assertFailure("Cannot Start Example", "The end time must be a whole number of seconds, but it is \"abc\".", USAGE)
	}

	@Test
	fun `exampleGui without an end time says so and shows the usage`() {
		main.runExampleGui(arrayOf("exampleGui", ExampleNames.SHUNTING_LOOP), exitCodes::add)

		assertFailure("Cannot Start Example", "The end time must be a whole number of seconds, but it is missing.", USAGE)
	}

	@Test
	fun `exampleGui with an unknown name lists the examples and shows the usage`() {
		main.runExampleGui(arrayOf("exampleGui", "noSuchExample", "60"), exitCodes::add)

		assertFailure("Cannot Start Example", "\"noSuchExample\"", ExampleNames.SHUNTING_LOOP, USAGE)
	}

	@Test
	fun `exampleGui with a bad seed names the seed`() {
		main.runExampleGui(arrayOf("exampleGui", ExampleNames.PRAHA_HLAVNI_NADRAZI, "60", "x7"), exitCodes::add)

		assertFailure("Cannot Start Example", "The seed must be a whole number, but it is \"x7\".", USAGE)
	}

	@Test
	fun `a file outside the start directory gives one message with that reason, also when it does not exist`() {
		main.loadGui(arrayOf("edit", "/no/such/directory/layout.xml"), exitCodes::add)

		assertFailure("Cannot Open File", "layout.xml", "Refusing to open file outside user directory")
	}

	@Test
	fun `a directory instead of a file gives the problem without a Java class name`() {
		main.loadGui(arrayOf("edit", DIRECTORY.path), exitCodes::add)

		assertFailure("Cannot Open File", "(")
		assertThat(dialogs.single().second).doesNotContain("Exception")
	}

	@Test
	fun `edit without a display says so and exits`() {
		every { frame.setContext(any()) } throws HeadlessException()

		main.loadGui(arrayOf("edit"), exitCodes::add)

		SwingUtilities.invokeAndWait {}
		assertFailure("Cannot Start", NO_DISPLAY)
	}

	@Test
	fun `a window that Koin cannot create without a display gives the same message`() {
		// The window is created by Koin, which wraps the exception (InstanceCreationException).
		getKoin().loadModules(listOf(module { single<Frame> { throw HeadlessException() } }), allowOverride = true)

		main.loadGui(arrayOf("edit"), exitCodes::add)

		SwingUtilities.invokeAndWait {}
		assertFailure("Cannot Start", NO_DISPLAY)
	}

	@Test
	fun `a window that Koin cannot create names the deepest cause`() {
		getKoin().loadModules(listOf(module { single<Frame> { error("no font") } }), allowOverride = true)

		main.loadGui(arrayOf("edit"), exitCodes::add)

		SwingUtilities.invokeAndWait {}
		assertFailure("Cannot Start", "Cannot open the window: no font")
	}

	@Test
	fun `simgui without a display says so and exits`() {
		every { frame.setContext(any()) } throws HeadlessException()
		val file = File(DIRECTORY, "good.xml").apply { writeText(LayoutVariants.vyhybna()) }

		main.loadSimWithGui(arrayOf("simgui", file.path), exitCodes::add)

		SwingUtilities.invokeAndWait {}
		assertFailure("Cannot Start", NO_DISPLAY)
		verify(exactly = 0) { frame.startSimulation(any(), any()) }
	}

	@Test
	fun `a dialog that fails does not take the exit code away`() {
		main.showGuiStartFailure = { _, _ -> error("no dialog") }

		assertFailsWith<IllegalStateException> { main.loadGui(arrayOf("edit", missingFile()), exitCodes::add) }

		assertThat(exitCodes).containsExactly(GUI_START_FAILED_EXIT_CODE)
	}

	@Test
	fun `the dialog does nothing without a display`() {
		assumeTrue(GraphicsEnvironment.isHeadless(), "needs a JVM without a display")
		showGuiStartFailureDialog("Title", "Text")
	}

	@Test
	fun `exampleGui without arguments shows its usage and does not fail`() {
		main.runExampleGui(arrayOf("exampleGui"), exitCodes::add)

		assertThat(exitCodes).isEmpty()
		assertThat(dialogs).isEmpty()
	}

	@Test
	fun `a headless mode with a bad argument opens no dialog`() {
		assertThat(main.loadSim(arrayOf("sim", brokenFile()), exitCodes::add)).isEqualTo(RunOutcome.NOT_STARTED)
		assertThat(main.runExample(arrayOf("example", ExampleNames.SHUNTING_LOOP, "abc"), exitCodes::add))
			.isEqualTo(RunOutcome.NOT_STARTED)

		assertThat(dialogs).isEmpty()
		assertThat(exitCodes).isEmpty()
	}

	@Test
	fun `a good start opens the window and does not exit`() {
		main.loadGui(arrayOf("edit"), exitCodes::add)

		verify(timeout = 60_000) { frame.isVisible = true }
		assertThat(dialogs).isEmpty()
		assertThat(exitCodes).isEmpty()
	}

	@Test
	fun `edit with a good file opens the window and does not exit`() {
		val file = File(DIRECTORY, "good.xml").apply { writeText(LayoutVariants.vyhybna()) }

		main.loadGui(arrayOf("edit", file.path), exitCodes::add)

		SwingUtilities.invokeAndWait {}
		verify(exactly = 1) { frame.isVisible = true }
		verify(exactly = 0) { frame.startSimulation(any(), any()) }
		assertThat(dialogs).isEmpty()
		assertThat(exitCodes).isEmpty()
	}
}
