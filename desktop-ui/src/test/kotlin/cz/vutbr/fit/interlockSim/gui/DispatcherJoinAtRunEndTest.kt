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
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.Main
import cz.vutbr.fit.interlockSim.RunFailureEnd
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationPacing
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.agentDriverLoopOrNull
import cz.vutbr.fit.interlockSim.dispatcher.dispatcherRuntimeOrNull
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.publish
import cz.vutbr.fit.interlockSim.gui.SimulationController.SimulationStatus.STOPPED
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.testutil.DispatcherThreads
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.module.Module
import org.koin.test.get
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities

/**
 * The join of the dispatcher thread at every run end, and the run's one end cause (Issue #1586, closing #1549), in
 * the GUI ([SimulationController]) and headless (`Main.runExampleContext`): the thread has ended when STOPPED is
 * published and when the run JSON is written, the run JSON is written before the scope closes, a join that times
 * out is logged at WARN and recorded as `dispatcherJoinTimeoutSeconds`, and a Stop on the EDT returns while the
 * dispatcher thread is alive. The waits are latches and conditions under the class timeout; nothing asserts
 * elapsed time.
 */
@Tag("integration-test")
@DisplayName("The dispatcher thread is joined at every run end, with one end cause (#1586)")
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class DispatcherJoinAtRunEndTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
	private val appender = ListAppender<ILoggingEvent>()

	@BeforeEach
	fun attachLog() {
		appender.start()
		rootLogger.addAppender(appender)
	}

	@AfterEach
	fun detachLog() {
		rootLogger.detachAppender(appender)
	}

	/** The four ways a run ends, and the end cause each records. */
	enum class RunEnd(
		val cause: RunEndCause
	) {
		NATURAL(RunEndCause.NATURAL_COMPLETION),
		USER_STOP(RunEndCause.MANUAL_STOP),
		WATCHDOG(RunEndCause.DISPATCHER_FAILURE_BOUND),
		PROCESS_FAILURE(RunEndCause.PROCESS_FAILED)
	}

	/** A main process that throws on its second control step (as `MainRunExampleMainProcessFailureTest`). */
	private class FailingMainProcess : LoopProcess() {
		private var steps = 0

		override suspend fun iteration() {
			steps++
			if (steps == 2) error("main process failure injected by the test")
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
		}
	}

	private fun shuntingLoop(
		examples: Map<String, (SimulationContextFactory, Array<String>) -> SimulationContext>,
		end: RunEnd
	): DefaultSimulationContext {
		val endTime = if (end == RunEnd.NATURAL) SHORT_END_TIME else LONG_END_TIME
		val context =
			createExampleContextFromMap(
				examples,
				get<SimulationContextFactory>(),
				ExampleNames.SHUNTING_LOOP,
				endTime.toString()
			)
		when (end) {
			RunEnd.WATCHDOG -> runtimeOf(context).reportFailureBound(IllegalStateException("bound injected by the test"))
			RunEnd.PROCESS_FAILURE -> context.setMainProcess(FailingMainProcess())
			else -> Unit
		}
		return context
	}

	private fun runtimeOf(context: DefaultSimulationContext): DispatcherRuntime =
		checkNotNull(context.scope.dispatcherRuntimeOrNull()) { "no dispatcher runtime published" }

	@ParameterizedTest(name = "GUI: {0}")
	@EnumSource(RunEnd::class)
	fun `a GUI run end joins the dispatcher thread before its one STOPPED, with its own end cause`(end: RunEnd) {
		val before = DispatcherThreads.live().toSet()
		val context = shuntingLoop(get<ExampleRegistry>().guiExamples, end)
		val runtime = runtimeOf(context)
		val emissions = AtomicInteger()
		val aliveAtStopped = AtomicReference<List<Thread>>()
		val controller =
			SimulationController(onStateChanged = {
				if (it == STOPPED) {
					emissions.incrementAndGet()
					aliveAtStopped.set(DispatcherThreads.live() - before)
				}
			}).apply { setSpeed(SimulationPacing.MAX_SPEED) }
		try {
			controller.start(context)
			if (end == RunEnd.USER_STOP) {
				val driverLoop = checkNotNull(context.scope.agentDriverLoopOrNull())
				awaitTrueWithin("the driver loop did not cycle once", GUARD_MILLIS) { driverLoop.cycleCount != 0L }
				controller.stop()
			}
			controller.awaitStopped(GUARD_MILLIS)
		} finally {
			controller.stopAndAwaitStopped(GUARD_MILLIS)
			context.close()
		}

		assertThat(emissions.get(), name = "STOPPED emissions").isEqualTo(1)
		assertThat(aliveAtStopped.get(), name = "dispatcher threads alive at STOPPED")
			.isNotNull()
			.transform {
				it.isEmpty()
			}.isTrue()
		assertThat(runtime.joinTimeoutSeconds, name = "join time-out").isNull()
		assertThat(controller.lastRunJoinTimeoutSeconds, name = "published join time-out").isNull()
		assertThat(RunFailureEnd.guiRunEndCause(controller.lastRunEnd), name = "end cause").isEqualTo(end.cause)
	}

	/**
	 * There is no headless user-stop case in this matrix: `Main`'s modes have no stop driver, and a graceful
	 * headless stop records the natural cause (pinned in `HostRunEndContextTest`).
	 */
	@ParameterizedTest(name = "headless: {0}")
	@EnumSource(RunEnd::class, names = ["NATURAL", "WATCHDOG", "PROCESS_FAILURE"])
	fun `a headless run end joins the dispatcher thread before the run JSON, which comes before the scope closes`(
		end: RunEnd,
		@TempDir root: Path
	) {
		val before = DispatcherThreads.live().toSet()
		val context = shuntingLoop(get<ExampleRegistry>().examples, end)
		val events = CopyOnWriteArrayList<String>()
		context.scope.declare(DispatcherRunConfig(runId = RUN_ID, runsRoot = root.toString()))
		context.scope.declare<RunSnapshotStore>(
			ObservingStore(DefaultRunSnapshotStore(root)) {
				val alive = DispatcherThreads.live() - before
				events += "run JSON (dispatcher threads alive: ${alive.size}, scope closed: ${context.scope.closed})"
			}
		)
		val endTime = if (end == RunEnd.NATURAL) SHORT_END_TIME else LONG_END_TIME

		get<Main>().runExampleContext(context, endTime.toDouble(), ExampleNames.SHUNTING_LOOP)
		events += "returned (scope closed: ${context.scope.closed})"

		assertThat(events.toList()).containsExactly(
			"run JSON (dispatcher threads alive: 0, scope closed: false)",
			"returned (scope closed: true)"
		)
		val snapshot = DefaultRunSnapshotStore(root).readAll(root).single()
		// A natural end of this short horizon may be judged STARVED (Issue #930); the other ends name their cause.
		val expected = if (end == RunEnd.NATURAL) setOf(end.cause, RunEndCause.STARVED) else setOf(end.cause)
		assertThat(snapshot.endCause in expected, name = "end cause ${snapshot.endCause}").isTrue()
		assertThat(snapshot.dispatcherJoinTimeoutSeconds, name = "join time-out").isNull()
	}

	/**
	 * A dispatcher thread that ignores the stop: the join times out at the injected bound, is logged at WARN and is
	 * recorded in the run JSON; the end cause stays the run's own. Released afterwards, the leaked thread's post goes
	 * to its own run's hand-off, which the stop ended: it is refused and reaches no later run.
	 */
	@Test
	fun `a headless join that times out is logged and recorded, and the leaked thread posts into no run`(
		@TempDir root: Path
	) {
		val name = ExampleNames.MULTI_TRAIN_LOOP
		val context = consoleExample(name, SHORT_END_TIME)
		context.scope.declare(
			DispatcherRunConfig(runId = RUN_ID, runsRoot = root.toString(), watchdogGraceSeconds = SHORT_BOUND_SECONDS)
		)
		context.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(root))
		val blocking = BlockingRuntime()
		context.scope.publish(blocking.runtime)

		get<Main>().runExampleContext(context, SHORT_END_TIME.toDouble(), name)
		blocking.releaseAndJoin()

		val snapshot = DefaultRunSnapshotStore(root).readAll(root).single()
		assertThat(snapshot.dispatcherJoinTimeoutSeconds, name = "join time-out").isEqualTo(SHORT_BOUND_SECONDS)
		assertThat(snapshot.endCause, name = "end cause").isNotNull().transform { it != RunEndCause.MANUAL_STOP }.isTrue()
		assertThat(appender.list).any {
			it.transform { e -> e.level == Level.WARN && e.formattedMessage.contains("did not end within") }.isTrue()
		}
		assertThat(blocking.lateLeakedPostAccepted.get(), name = "leaked post accepted").isEqualTo(false)
		assertThat(blocking.handOff.refusedPosts, name = "refused leaked posts").isEqualTo(1L)
	}

	@Test
	fun `a GUI join that times out is published with the run's STOPPED`() {
		val context = consoleExample(ExampleNames.MULTI_TRAIN_LOOP, SHORT_END_TIME)
		val blocking = BlockingRuntime()
		context.scope.publish(blocking.runtime)
		val controller =
			SimulationController().apply {
				setSpeed(SimulationPacing.MAX_SPEED)
				joinBoundOverride = SHORT_BOUND_SECONDS
			}
		try {
			controller.start(context)
			controller.awaitStopped(GUARD_MILLIS)
		} finally {
			blocking.releaseAndJoin()
			context.close()
		}

		assertThat(controller.lastRunJoinTimeoutSeconds, name = "published join time-out").isEqualTo(SHORT_BOUND_SECONDS)
		assertThat(RunFailureEnd.guiRunEndCause(controller.lastRunEnd)).isEqualTo(RunEndCause.NATURAL_COMPLETION)
	}

	/**
	 * Stop on the EDT while the planner blocks: [SimulationController.stop] returns while the dispatcher thread is
	 * alive, and the join itself refuses the EDT.
	 */
	@Test
	fun `a Stop on the EDT returns while the dispatcher thread is alive, and the join refuses the EDT`() {
		val context = consoleExample(ExampleNames.MULTI_TRAIN_LOOP, LONG_END_TIME)
		val blocking = BlockingRuntime()
		context.scope.publish(blocking.runtime)
		val controller = SimulationController()
		var aliveAfterStop = false
		var joinOnEdt: Throwable? = null
		try {
			controller.start(context)
			check(blocking.entered.await(GUARD_SECONDS, TimeUnit.SECONDS)) { "the planner never ran" }

			SwingUtilities.invokeAndWait {
				controller.stop()
				aliveAfterStop = blocking.thread.get()?.isAlive == true
				joinOnEdt = runCatching { blocking.runtime.join(SHORT_BOUND_SECONDS) }.exceptionOrNull()
			}
		} finally {
			blocking.releaseAndJoin()
			controller.awaitStopped(GUARD_MILLIS)
			context.close()
		}

		assertThat(aliveAfterStop, name = "dispatcher thread alive when stop() returned").isTrue()
		assertThat(joinOnEdt).isNotNull().isInstanceOf(IllegalStateException::class)
		assertThat(RunFailureEnd.guiRunEndCause(controller.lastRunEnd)).isEqualTo(RunEndCause.MANUAL_STOP)
	}

	private fun consoleExample(
		name: String,
		endTime: Long
	): DefaultSimulationContext =
		createExampleContextFromMap(
			get<ExampleRegistry>().examples,
			get<SimulationContextFactory>(),
			name,
			endTime.toString()
		)

	/**
	 * A dispatcher runtime whose planner blocks and ignores the stop's cancel and interrupt until [releaseAndJoin];
	 * then it posts once into its run's direct hand-off, which the stop ended.
	 *
	 * The runtime has no control-step barrier, so a short run could end before the driver thread entered the action
	 * (#1673 review): its thread's `start()` returns only once the action has entered, and the run starts after it.
	 */
	private class BlockingRuntime {
		val handOff = DirectDecisionHandOff()
		val entered = CountDownLatch(1)
		val thread = AtomicReference<Thread?>()
		val lateLeakedPostAccepted = AtomicReference<Boolean?>()
		private val release = Semaphore(0)
		private val posted = CountDownLatch(1)
		val runtime =
			DispatcherRuntime { name, body -> EnteringThread(body, name, entered).also { thread.set(it) } }
				.apply {
					install(handOff = handOff) {
						entered.countDown()
						release.acquireUninterruptibly()
						lateLeakedPostAccepted.set(
							handOff.postAll(listOf(HighLevelCommand.ApproveTrain("T1")), ActionAuthor.RULE_BASED, "leaked")
						)
						posted.countDown()
					}
				}

		fun releaseAndJoin() {
			release.release()
			if (entered.count == 0L) check(posted.await(GUARD_SECONDS, TimeUnit.SECONDS)) { "the leaked thread hung" }
			thread.get()?.join(GUARD_MILLIS)
		}
	}

	/** A daemon driver thread whose [start] returns once the driver action has counted [entered] down. */
	private class EnteringThread(
		body: Runnable,
		name: String,
		private val entered: CountDownLatch
	) : Thread(body, name) {
		init {
			isDaemon = true
		}

		override fun start() {
			super.start()
			check(entered.await(GUARD_SECONDS, TimeUnit.SECONDS)) { "the driver action never entered" }
		}
	}

	/** Runs [beforeWrite] on the writing thread, then writes through [delegate]. */
	private class ObservingStore(
		private val delegate: RunSnapshotStore,
		private val beforeWrite: () -> Unit
	) : RunSnapshotStore by delegate {
		override fun write(snapshot: DispatcherRunSnapshot): Path {
			beforeWrite()
			return delegate.write(snapshot)
		}
	}

	private companion object {
		const val LONG_END_TIME = 3_600L
		const val SHORT_END_TIME = 20L
		const val GUARD_SECONDS = 30L
		const val GUARD_MILLIS = 30_000L
		const val SHORT_BOUND_SECONDS = 0.05
		const val RUN_ID = "join-at-run-end_r01"
	}
}
