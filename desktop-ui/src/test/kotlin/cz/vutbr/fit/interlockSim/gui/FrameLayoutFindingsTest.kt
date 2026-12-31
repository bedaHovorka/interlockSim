/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.Main
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.testutil.LayoutVariants
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.test.get
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** What the main window shows about a layout from a file at the start of its run (Issue #1955). */
@DisplayName("Frame shows the findings of a layout from a file (#1955)")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class FrameLayoutFindingsTest : AbstractFrameTestBase() {
	private companion object {
		val LAYOUT_DIR = File("build/tmp/frameLayoutFindingsTest")
		const val WAIT_SECONDS = 20L
		const val POLL_MILLIS = 10L
	}

	private lateinit var frame: Frame
	private val dialogs = CopyOnWriteArrayList<List<String>>()
	private val opened = CopyOnWriteArrayList<SimulationContext>()

	@BeforeEach
	override fun setUp() {
		super.setUp()
		runOnEDT {
			frame = Frame()
			frame.showNoDispatcher = { dialogs += it }
			frames.add(frame)
		}
	}

	@AfterEach
	override fun tearDown() {
		if (this::frame.isInitialized) frame.stopSimulationAndAwaitStopped()
		opened.forEach { it.close() }
		LAYOUT_DIR.deleteRecursively()
		super.tearDown()
	}

	private fun load(file: File): SimulationContext =
		(frame.jMenuBar as MenuBar).loadSimulationContext(file).also { opened += it }

	/** Opens [xml] and starts it as Simulation, Start... does. */
	private fun startFromMenu(xml: String) {
		val file = LayoutVariants.writeBelowWorkingDirectory(LAYOUT_DIR, "layout.xml", xml)
		val context = load(file)
		runOnEDT { startSimulationFromFile(frame, context, file, RunRecipe { load(file) }) }
	}

	private fun isRunning(): Boolean {
		var running = false
		runOnEDT { running = frame.simulationController.isRunning() }
		return running
	}

	private fun awaitRunning() {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
		while (!isRunning()) {
			check(System.nanoTime() < deadline) { "No run started within $WAIT_SECONDS s" }
			Thread.sleep(POLL_MILLIS)
		}
	}

	private fun selectedTab(): Int {
		var tab = -1
		runOnEDT { tab = frame.bottomTabs.selectedIndex }
		return tab
	}

	private fun shownWarnings(): Int {
		var count = 0
		runOnEDT { count = frame.warningPanel.warningCount }
		return count
	}

	@Test
	fun `a layout that does not fit shows one dialog with its reasons and starts, also by Start again`() {
		startFromMenu(LayoutVariants.fixture("station-home-signal-facing-away.xml"))
		awaitRunning()

		assertThat(dialogs.size, name = "dialogs").isEqualTo(1)
		assertThat(dialogs.first().first(), name = "first reason").contains("zA")

		frame.stopSimulationAndAwaitStopped()
		runOnEDT { frame.startAgain() }
		awaitRunning()
		assertThat(dialogs.size, name = "dialogs after Start again").isEqualTo(2)
	}

	@Test
	fun `crossing tracks are in the Warnings tab after the start and after Start again, without a dialog`() {
		startFromMenu(LayoutVariants.cervenyUjezd())
		awaitRunning()
		val first = shownWarnings()
		assertThat(first, name = "notices").isGreaterThan(0)
		assertThat(selectedTab(), name = "selected tab").isEqualTo(BottomPane.TAB_WARNINGS)

		frame.stopSimulationAndAwaitStopped()
		runOnEDT { frame.startAgain() }
		awaitRunning()

		assertThat(shownWarnings(), name = "notices after Start again").isEqualTo(first)
		assertThat(selectedTab(), name = "selected tab after Start again").isEqualTo(BottomPane.TAB_WARNINGS)
		assertThat(dialogs, name = "dialogs").isEmpty()
	}

	@Test
	fun `a context that is replaced while the dialog is open does not start`() {
		val file =
			LayoutVariants.writeBelowWorkingDirectory(
				LAYOUT_DIR,
				"layout.xml",
				LayoutVariants.fixture("station-home-signal-facing-away.xml")
			)
		val context = load(file)
		val other = load(file)
		runOnEDT {
			frame.showNoDispatcher = {
				dialogs += it
				frame.setContext(other)
			}
			frame.setContext(context)
			frame.startSimulation("layout.xml")
		}

		assertThat(dialogs.size, name = "dialogs").isEqualTo(1)
		assertThat(isRunning(), name = "running").isFalse()
	}

	@Test
	fun `simgui builds the same findings`() {
		val file =
			LayoutVariants.writeBelowWorkingDirectory(
				LAYOUT_DIR,
				"layout.xml",
				LayoutVariants.fixture("station-home-signal-facing-away.xml")
			)
		val context = get<Main>().simulationContextOf(arrayOf("simgui", file.path)).also { opened += it }
		runOnEDT {
			frame.setContext(context)
			frame.startSimulation("layout.xml")
		}
		awaitRunning()

		assertThat(dialogs.size, name = "dialogs").isEqualTo(1)
	}

	@Test
	fun `the dialog text names each reason and says that the run starts`() {
		val text = noDispatcherText(listOf("first reason", "second reason"))

		assertThat(text.lines().filter { it.startsWith("- ") }).containsExactly("- first reason", "- second reason")
		assertThat("The simulation starts" in text, name = "says that the run starts").isTrue()
	}
}
