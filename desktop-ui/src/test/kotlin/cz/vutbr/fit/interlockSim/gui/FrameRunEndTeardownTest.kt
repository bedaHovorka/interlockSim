/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.any
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.agentDriverLoopOrNull
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.testutil.DispatcherThreads
import cz.vutbr.fit.interlockSim.testutil.MockSimulationContext
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.createMockShuntingContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.test.get
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/**
 * The Frame side of a Stop and a window close (Issue #1586 teardown rule): the monitor thread is the only STOPPED
 * publisher, so the window close of a run in flight continues in the STOPPED handler -- the join, the run JSON, the
 * close of the context's scope, then the exit -- with a fallback that exits without the run JSON; a replaced
 * context is closed after the STOPPED; Start and Start again during a stop are refused. Needs a display (skipped
 * without one, like every [AbstractFrameTestBase] class; run locally with `DISPLAY`).
 */
@DisplayName("Frame: a Stop and a window close wait for the run's STOPPED (#1586)")
class FrameRunEndTeardownTest : AbstractFrameTestBase() {
	private lateinit var frame: Frame
	private val events = CopyOnWriteArrayList<String>()
	private val exited = CountDownLatch(1)
	private val release = CountDownLatch(1)
	private val frameLogger = LoggerFactory.getLogger(RunEndContinuations::class.java) as Logger
	private val appender = ListAppender<ILoggingEvent>()

	@BeforeEach
	override fun setUp() {
		super.setUp()
		appender.start()
		frameLogger.addAppender(appender)
		SwingUtilities.invokeAndWait {
			frame = Frame()
			frames.add(frame)
			frame.windowLifecycle.exit = { code ->
				events += "exit $code"
				exited.countDown()
			}
		}
	}

	@AfterEach
	override fun tearDown() {
		release.countDown()
		frameLogger.detachAppender(appender)
		if (this::frame.isInitialized) frame.stopSimulationAndAwaitStopped()
		super.tearDown()
	}

	/** A mock context whose run holds, ignoring the stop's interrupt, until [release]; [running] when it holds. */
	private fun holdingContext(running: CountDownLatch = CountDownLatch(1)): MockSimulationContext =
		createMockShuntingContext().also { context ->
			context.addPropertyChangeListener { event ->
				if (event.propertyName == "frozen" && !SwingUtilities.isEventDispatchThread()) {
					running.countDown()
					while (release.count > 0L) {
						val _ = runCatching { release.await() }
					}
				}
			}
		}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a window close during a run joins, writes the run JSON, closes the scope, then exits`(
		@TempDir root: Path
	) {
		val before = DispatcherThreads.live().toSet()
		val context =
			createExampleContextFromMap(
				get<ExampleRegistry>().guiExamples,
				get<SimulationContextFactory>(),
				ExampleNames.SHUNTING_LOOP,
				LONG_END_TIME
			)
		context.scope.declare(DispatcherRunConfig(runId = RUN_ID, runsRoot = root.toString()))
		context.scope.declare<RunSnapshotStore>(
			object : RunSnapshotStore by DefaultRunSnapshotStore(root) {
				private val delegate = DefaultRunSnapshotStore(root)

				override fun write(snapshot: DispatcherRunSnapshot): Path {
					val alive = DispatcherThreads.live() - before
					events += "run JSON ${snapshot.endCause} (threads alive ${alive.size}, scope closed ${context.scope.closed})"
					return delegate.write(snapshot)
				}
			}
		)
		frame.windowLifecycle.exit = { code ->
			events += "exit $code (scope closed ${context.scope.closed})"
			exited.countDown()
		}
		SwingUtilities.invokeAndWait {
			frame.setContext(context)
			frame.startSimulation("teardown-order")
		}
		val driverLoop = checkNotNull(context.scope.agentDriverLoopOrNull())
		awaitTrueWithin("the driver loop did not cycle once", DRIVER_LOOP_BOUND_MILLIS) { driverLoop.cycleCount != 0L }

		SwingUtilities.invokeAndWait { frame.requestClose() }
		assertThat(exited.await(GUARD_SECONDS, TimeUnit.SECONDS), name = "exited").isTrue()

		assertThat(events.toList()).containsExactly(
			"run JSON MANUAL_STOP (threads alive 0, scope closed false)",
			"exit 0 (scope closed true)"
		)
		assertThat(DefaultRunSnapshotStore(root).readAll(root).size, name = "run JSON files").isEqualTo(1)
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a window close whose run does not end within the fallback logs a WARN and exits without the run JSON`() {
		val running = CountDownLatch(1)
		val context = holdingContext(running)
		SwingUtilities.invokeAndWait {
			frame.closeFallbackMillis = { SHORT_FALLBACK_MILLIS }
			frame.setContext(context)
			frame.startSimulation()
		}
		assertThat(running.await(GUARD_SECONDS, TimeUnit.SECONDS), name = "run holding").isTrue()

		SwingUtilities.invokeAndWait { frame.requestClose() }
		assertThat(exited.await(GUARD_SECONDS, TimeUnit.SECONDS), name = "exited").isTrue()

		assertThat(events.toList()).containsExactly("exit 0")
		assertThat(frame.simulationController.isRunning(), name = "run still alive at the exit").isTrue()
		assertThat(context.closeCount, name = "context closes").isEqualTo(0)
		assertThat(appender.list).any {
			it.transform { e -> e.level == Level.WARN && e.formattedMessage.contains("without its run JSON") }.isTrue()
		}
		release.countDown()
		frame.awaitRunStopped()
		assertThat(events.toList(), name = "a late STOPPED adds nothing").containsExactly("exit 0")
		context.close()
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `setContext during a stop closes the old context only after its STOPPED`() {
		val running = CountDownLatch(1)
		val old = holdingContext(running)
		val next = createMockShuntingContext()
		SwingUtilities.invokeAndWait {
			frame.setContext(old)
			frame.startSimulation()
		}
		assertThat(running.await(GUARD_SECONDS, TimeUnit.SECONDS), name = "run holding").isTrue()

		SwingUtilities.invokeAndWait { frame.setContext(next) }
		assertThat(old.closeCount, name = "old context closes during the stop").isEqualTo(0)

		release.countDown()
		frame.awaitRunStopped()
		assertThat(old.closeCount, name = "old context closes after STOPPED").isEqualTo(1)
		next.close()
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `Start and Start again during a stop are refused`() {
		val running = CountDownLatch(1)
		val context = holdingContext(running)
		val built = CopyOnWriteArrayList<SimulationContext>()
		SwingUtilities.invokeAndWait {
			frame.setContext(context)
			frame.startSimulation("refused", RunRecipe { createMockShuntingContext().also { built += it } })
		}
		assertThat(running.await(GUARD_SECONDS, TimeUnit.SECONDS), name = "run holding").isTrue()
		val stoppingRunner = frame.simulationController.runner

		SwingUtilities.invokeAndWait {
			frame.stopSimulation()
			frame.startSimulation()
			frame.startAgain()
			assertThat(frame.runInFlight, name = "in flight during the stop").isTrue()
		}

		assertThat(frame.simulationController.runner, name = "runner during the stop").isSameInstanceAs(stoppingRunner)
		assertThat(built.size, name = "contexts built during the stop").isEqualTo(0)
		release.countDown()
		frame.awaitRunStopped()
		assertThat(frame.simulationController.isRunning(), name = "running after the refused starts").isFalse()
		context.close()
	}

	/**
	 * kotlin-tech-lead Phase 4 F1: Simulation, then "Start..." of another file while a run is running. The menu shows
	 * the new context, which stops the running run; the new run starts once the old run's STOPPED was handled,
	 * instead of being refused while the stop is in progress.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `Start of another file during a running run starts it after the old run's STOPPED`() {
		val running = CountDownLatch(1)
		val old = holdingContext(running)
		val nextRunning = CountDownLatch(1)
		val nextRelease = CountDownLatch(1)
		val next =
			createMockShuntingContext().also { context ->
				context.addPropertyChangeListener { event ->
					if (event.propertyName == "frozen" && !SwingUtilities.isEventDispatchThread()) {
						nextRunning.countDown()
						while (nextRelease.count > 0L) {
							val _ = runCatching { nextRelease.await() }
						}
					}
				}
			}
		try {
			SwingUtilities.invokeAndWait {
				frame.setContext(old)
				frame.startSimulation()
			}
			assertThat(running.await(GUARD_SECONDS, TimeUnit.SECONDS), name = "old run holding").isTrue()

			SwingUtilities.invokeAndWait { startSimulationFromFile(frame, next, File("next.xml")) }
			assertThat(nextRunning.count, name = "the next run waits for the old run's STOPPED").isEqualTo(1L)

			release.countDown()
			assertThat(nextRunning.await(GUARD_SECONDS, TimeUnit.SECONDS), name = "the next run started").isTrue()
			assertThat(frame.simulationController.isRunning(), name = "next run running").isTrue()
			assertThat(old.closeCount, name = "old context closed after its STOPPED").isEqualTo(1)
		} finally {
			nextRelease.countDown()
			frame.stopSimulationAndAwaitStopped()
			next.close()
		}
	}

	private companion object {
		const val LONG_END_TIME = "3600"
		const val DRIVER_LOOP_BOUND_MILLIS = 30_000L
		const val GUARD_SECONDS = 30L
		const val SHORT_FALLBACK_MILLIS = 50
		const val RUN_ID = "frame-teardown_r01"
	}
}
