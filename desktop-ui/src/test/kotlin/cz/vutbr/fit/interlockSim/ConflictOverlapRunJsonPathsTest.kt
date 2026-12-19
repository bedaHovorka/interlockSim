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
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.test.get
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Review finding of #1616: every path that writes a run JSON records a measured R40 count, also the paths that wire
 * no dispatcher: the JVM `sim` mode ([Main.runSimulationContext]) and the multi-train examples, console and GUI
 * (their shared `ExampleRegistry.withExampleContext`).
 */
@DisplayName("Every run-JSON path records the R40 count (#1616)")
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ConflictOverlapRunJsonPathsTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@Test
	fun `a sim run of a network file records a measured count`(
		@TempDir root: Path
	) {
		val stream =
			checkNotNull(javaClass.classLoader.getResourceAsStream(BuiltinNetworks.VYHYBNA_XML_PATH)) { "no vyhybna" }
		val context =
			stream.use { get<SimulationContextFactory>().createContext(it) as DefaultSimulationContext }.tracked()
		context.getInOuts()
		context.inRunsRoot(root)

		get<Main>().runSimulationContext(context, null, SIM_RUN_NAME)

		val overlaps = readSingle(root).railwayOutcome.conflictOverlaps
		assertThat(overlaps, name = "R40 count of the sim run").isNotNull()
		assertThat(overlaps!!.anyEpisode, name = "an episode on vyhybna").isEqualTo(false)
	}

	@Test
	fun `a console multi-train example records a measured count`(
		@TempDir root: Path
	) {
		assertMeasured(ExampleNames.MULTI_TRAIN_LOOP, get<ExampleRegistry>().examples, root)
	}

	@Test
	fun `a console three-train example records a measured count`(
		@TempDir root: Path
	) {
		assertMeasured(ExampleNames.THREE_TRAIN_LOOP, get<ExampleRegistry>().examples, root)
	}

	@Test
	fun `a GUI multi-train example context carries the count before its run`() {
		val example = ExampleNames.MULTI_TRAIN_LOOP
		val factory = checkNotNull(get<ExampleRegistry>().guiExamples[example]) { "$example: no GUI example" }
		val context =
			(factory(get<SimulationContextFactory>(), arrayOf("example", example, END_TIME)) as DefaultSimulationContext)
				.tracked()

		assertThat(context.getMetricsServices().getMetricsCollectionService().hasConflictOverlaps(), name = example)
			.isEqualTo(true)
	}

	@Test
	fun `a simgui context of a network file carries the count before its run`() {
		val xmlFile = File(SIMGUI_FIXTURE_DIR.apply { mkdirs() }, "vyhybna.xml")
		checkNotNull(javaClass.classLoader.getResourceAsStream(BuiltinNetworks.VYHYBNA_XML_PATH)) { "no vyhybna" }
			.use { input -> xmlFile.outputStream().use { input.copyTo(it) } }
		val context =
			(get<Main>().simulationContextOf(arrayOf("simgui", xmlFile.path)) as DefaultSimulationContext).tracked()

		assertThat(context.getMetricsServices().getMetricsCollectionService().hasConflictOverlaps(), name = "simgui")
			.isEqualTo(true)
	}

	private fun assertMeasured(
		example: String,
		registry: Map<String, (SimulationContextFactory, Array<String>) -> SimulationContext>,
		root: Path
	) {
		val factory = checkNotNull(registry[example]) { "$example: not registered" }
		val context =
			(factory(get<SimulationContextFactory>(), arrayOf("example", example, END_TIME)) as DefaultSimulationContext)
				.tracked()
				.inRunsRoot(root)

		get<Main>().runExampleContext(context, END_TIME.toDouble(), example)

		val overlaps = readSingle(root).railwayOutcome.conflictOverlaps
		assertThat(overlaps, name = "R40 count of $example").isNotNull()
		assertThat(overlaps!!.anyEpisode, name = "an episode of $example on vyhybna").isEqualTo(false)
	}

	private fun DefaultSimulationContext.inRunsRoot(root: Path): DefaultSimulationContext =
		also {
			it.scope.declare(DispatcherRunConfig(runId = RUN_ID, runsRoot = root.toString()))
			it.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(root))
		}

	private fun readSingle(root: Path): DispatcherRunSnapshot = DefaultRunSnapshotStore(root).readAll(root).single()

	private companion object {
		const val END_TIME = "30"
		const val RUN_ID = "r40-run-json-paths"
		const val SIM_RUN_NAME = "sim-vyhybna.xml"

		/** Below the working directory, as `Main.createContext` requires. */
		val SIMGUI_FIXTURE_DIR = File("build/tmp/conflictOverlapRunJsonPathsTest")
	}
}
