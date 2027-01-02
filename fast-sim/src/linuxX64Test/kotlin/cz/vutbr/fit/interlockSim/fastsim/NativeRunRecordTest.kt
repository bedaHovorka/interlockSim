/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.fastsim

import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.di.coreModule
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.sim.metrics.performanceLine
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A native run produces the run record of `:core` and the CLI prints it (Issue #676, Goal 6 SP5),
 * at run end and in the SIGINT partial summary, through [runRecordLine].
 *
 * @since Issue #676 (Goal 6 SP5)
 */
class NativeRunRecordTest {
	private companion object {
		const val END_TIME: Long = 600L

		/** Trains are still on the way here. Since Issue #2011 all 19 journeys of this run are complete at 600 s. */
		const val CUTOFF_END_TIME: Long = 500L
	}

	private var previousLogLevel: Level = KotlinLoggingConfiguration.direct.logLevel

	@BeforeTest
	fun setUp() {
		previousLogLevel = KotlinLoggingConfiguration.direct.logLevel
		KotlinLoggingConfiguration.direct.logLevel = Level.WARN
		startKoin { modules(coreModule) }
	}

	@AfterTest
	fun tearDown() {
		stopKoin()
		KotlinLoggingConfiguration.direct.logLevel = previousLogLevel
	}

	@Test
	fun `a native cervenyUjezd run produces its record and the CLI line shows it`() {
		NativeExampleRegistry.create(ExampleNames.CERVENY_UJEZD, CUTOFF_END_TIME, NativeContextFactory()).use { ctx ->
			ctx.run()

			val record = ctx.getMetricsServices().getRunRecordSource().runRecord()
			assertNotNull(record, "run record")
			assertEquals(RunEndClassification.CUTOFF_WITH_UNFINISHED_JOURNEYS, record.classification)
			assertTrue(record.trainsEntered > 0, "trains entered: ${record.trainsEntered}")
			assertEquals(record.summaryLine(), runRecordLine(ctx))
		}
	}

	/** Issue #1306 (Goal 6 SP8): the CLI prints the performance row too; presence and units only. */
	@Test
	fun `a native cervenyUjezd run prints its performance row`() {
		NativeExampleRegistry.create(ExampleNames.CERVENY_UJEZD, END_TIME, NativeContextFactory()).use { ctx ->
			ctx.run()

			val record = assertNotNull(ctx.getMetricsServices().getRunRecordSource().runRecord(), "run record")
			assertNotNull(record.performance, "performance row")
			val line = runPerformanceLine(ctx)
			assertEquals(record.performanceLine(), line)
			assertTrue(line.contains("real-time ratio "), line)
			assertTrue(line.contains("reservePath calls "), line)
		}
	}

	@Test
	fun `before the run ended the CLI line says the record is not available`() {
		NativeExampleRegistry.create(ExampleNames.SHUNTING_LOOP, END_TIME, NativeContextFactory()).use { ctx ->
			val line = runRecordLine(ctx)

			assertTrue(line.startsWith("Run record: not available"), line)
			val performance = runPerformanceLine(ctx)
			assertTrue(performance.startsWith("Performance: not available"), performance)
		}
	}
}
