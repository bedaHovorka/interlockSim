/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Unit test: Main's GUI starts hand the run name to Frame (Issue #1328), headless
*/

package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.context.EditingContext
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.gui.Frame
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.dsl.module
import java.io.File
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/**
 * `Main`'s two GUI starts hand [Frame.startSimulation] the name the run JSON records as `example`
 * (Issue #1328): `exampleGui` the example name, `simgui` the XML file's
 * [DispatcherRunSummaries.fileRunName], and `simgui` without a file no name.
 *
 * Headless on purpose: [Frame] is a relaxed mock bound over the Koin `single<Frame>`, so these run
 * on CI, where `GuiRunNamePersistenceTest` (which writes the real run JSON) is skipped for want
 * of a display. The simulation itself never starts, because the mock frame does nothing.
 *
 * Timing (Issue #1532): the condition decides, wall time does not. Each test waits until the frame
 * got its run name; [GUARD_SECONDS] is one deadlock guard, used both by `@Timeout` and by the
 * `verify` wait, and never an upper bound a loaded machine could reach. The cold start (resolving
 * [Main] and starting the EDT) runs in [warmUp], outside the test's budget.
 */
@DisplayName("Main hands the GUI run name to Frame (#1328)")
@Timeout(value = MainGuiRunNameTest.GUARD_SECONDS, unit = TimeUnit.SECONDS)
class MainGuiRunNameTest : KoinTestBase() {
	internal companion object {
		/** Deadlock guard only: under a 25 % CPU quota the cold first test took 19 s (#1532). */
		const val GUARD_SECONDS = 60L
		private const val GUARD_MS = GUARD_SECONDS * 1_000L

		/** The fixture's file name: what a `simgui` run from that file must be named. */
		private const val XML_FILE_NAME = "vyhybna.xml"

		/** Below the working directory, as `Main.createContext` requires. */
		private val FIXTURE_COPY_DIR = File("build/tmp/mainGuiRunNameTest")
	}

	private val frame = mockk<Frame>(relaxed = true)
	private val context = mockk<SimulationContext>(relaxed = true)
	private lateinit var main: Main

	override fun getTestModule(): Module = testModuleFull

	/** Runs after `KoinTestBase` started Koin; an override inside `includes` would not replace `Frame`. */
	@BeforeEach
	fun bindMockFrame() {
		getKoin().loadModules(listOf(module { single<Frame> { frame } }), allowOverride = true)
	}

	/**
	 * Cold-start work outside the test's budget: resolves [Main] (its dependencies are injected
	 * lazily, so the per-test overrides below still win) and starts the EDT.
	 */
	@BeforeEach
	@Timeout(value = GUARD_SECONDS, unit = TimeUnit.SECONDS)
	fun warmUp() {
		main = getKoin().get<Main>()
		SwingUtilities.invokeAndWait {}
	}

	@AfterEach
	fun deleteFixtureCopy() {
		FIXTURE_COPY_DIR.deleteRecursively()
	}

	@Test
	@DisplayName("exampleGui cervenyUjezd starts the frame with the example name")
	fun exampleGuiPassesExampleName() {
		val registry = mockk<ExampleRegistry>()
		every { registry.guiExamples } returns mapOf(ExampleNames.CERVENY_UJEZD to { _, _ -> context })
		every { registry.usesLlmDispatcher(any()) } returns false
		getKoin().loadModules(listOf(module { single<ExampleRegistry> { registry } }), allowOverride = true)

		main.runExampleGui(arrayOf("exampleGui", ExampleNames.CERVENY_UJEZD, "60"))

		verify(timeout = GUARD_MS) { frame.startSimulation(ExampleNames.CERVENY_UJEZD, isNull(inverse = true)) }
	}

	@Test
	@DisplayName("simgui with an XML file starts the frame with the file's base name and extension")
	fun simGuiWithFilePassesFileName() {
		overrideSimulationContextFactory()
		val xmlFile = fixtureCopyInWorkingDirectory()

		main.loadSimWithGui(arrayOf("simgui", xmlFile.path))

		verify(timeout = GUARD_MS) { frame.startSimulation(XML_FILE_NAME, isNull(inverse = true)) }
	}

	@Test
	@DisplayName("simgui without a file starts the frame with no run name")
	fun simGuiWithoutFilePassesNoName() {
		overrideSimulationContextFactory()

		main.loadSimWithGui(arrayOf("simgui"))

		verify(timeout = GUARD_MS) { frame.startSimulation(null, isNull(inverse = true)) }
	}

	private fun overrideSimulationContextFactory() {
		val factory = mockk<SimulationContextFactory>()
		every { factory.createContext(any<EditingContext>()) } returns context
		getKoin().loadModules(listOf(module { single<SimulationContextFactory> { factory } }), allowOverride = true)
	}

	private fun fixtureCopyInWorkingDirectory(): File {
		val file = File(FIXTURE_COPY_DIR.apply { mkdirs() }, XML_FILE_NAME)
		TestFixtures.loadShuntingXml().use { input -> file.outputStream().use { input.copyTo(it) } }
		return file
	}
}
