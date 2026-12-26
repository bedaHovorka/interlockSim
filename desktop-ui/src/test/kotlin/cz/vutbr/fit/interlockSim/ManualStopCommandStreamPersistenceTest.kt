/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482, fix round 1, Copilot thread Asm1y): a GUI manual stop persists the command stream after its run end.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.CommandStreamCapture
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.test.get
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * A manual stop of an LLM run reports STOPPED before the simulation thread delivers `RunEnded` (#1326). The
 * finalizer must not read the run's command stream then: it hands the write off to a background thread, which takes
 * the stream the simulation thread froze at the run end and persists it with the run. Here the context is not run;
 * the test plays the simulation thread and delivers the run end itself ([CommandStreamCapture.runEnded]).
 */
class ManualStopCommandStreamPersistenceTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun aiContext(root: Path): DefaultSimulationContext =
		createExampleContext(
			get<ExampleRegistry>(),
			get<SimulationContextFactory>(),
			"createShuntingLoopAIExample",
			ExampleNames.SHUNTING_LOOP_AI,
			"60"
		).also { it.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(root)) }

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a manual stop before the run end persists the command stream once the run end arrives`(
		@TempDir root: Path
	) {
		val context = aiContext(root)
		val capture = checkNotNull(context.scope.publishedOrNull<CommandStreamCapture>())

		val persisted =
			DispatcherRunSummaries.finishAndPersist(
				context.scope,
				RunEndCause.MANUAL_STOP,
				runEndWait = DispatcherRunSummaries.RunEndWait(attempts = 600, intervalMillis = 100)
			)
		val pending = checkNotNull(persisted.pending)
		val doneBeforeRunEnd = pending.isDone
		val simulation = Thread(capture::runEnded, "simulation").apply { start() }
		simulation.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
		val written = pending.get(WAIT_SECONDS, TimeUnit.SECONDS)

		assertThat(persisted.file, name = "file written in the call").isNull()
		assertThat(doneBeforeRunEnd, name = "write done before the run end").isFalse()
		assertThat(written, name = "file written after the run end").isNotNull()
		val snapshot = DefaultRunSnapshotStore(root).readAll(root).single()
		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.MANUAL_STOP)
		assertThat(snapshot.commandStream, name = "command stream").isNotNull()
		assertThat(snapshot.cyclesUndrained, name = "undrained cycles").isEqualTo(0L)
		// Issue #1622: the GUI gets the snapshot it shows from the handed-off run end, not from the call.
		assertThat(persisted.snapshot, name = "snapshot in the call").isNull()
		val shown = checkNotNull(persisted.pendingSnapshot).get(WAIT_SECONDS, TimeUnit.SECONDS)
		assertThat(shown?.runId, name = "the snapshot shown is the one written").isEqualTo(snapshot.runId)
		assertThat(shown?.commandStream, name = "with its command stream").isNotNull()
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a manual stop whose run end never comes persists the run without a command stream`(
		@TempDir root: Path
	) {
		val context = aiContext(root)

		val persisted =
			DispatcherRunSummaries.finishAndPersist(
				context.scope,
				RunEndCause.MANUAL_STOP,
				runEndWait = DispatcherRunSummaries.RunEndWait(attempts = 1, intervalMillis = 1)
			)
		val written = checkNotNull(persisted.pending).get(WAIT_SECONDS, TimeUnit.SECONDS)

		assertThat(written, name = "file written").isNotNull()
		val snapshot = DefaultRunSnapshotStore(root).readAll(root).single()
		assertThat(snapshot.commandStream, name = "command stream").isNull()
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a stop after the run end persists the command stream in the call`(
		@TempDir root: Path
	) {
		val context = aiContext(root)
		checkNotNull(context.scope.publishedOrNull<CommandStreamCapture>()).runEnded()

		val persisted = DispatcherRunSummaries.finishAndPersist(context.scope, RunEndCause.MANUAL_STOP)

		assertThat(persisted.pending, name = "handed off").isNull()
		assertThat(persisted.file, name = "file written in the call").isNotNull()
		assertThat(DefaultRunSnapshotStore(root).readAll(root).single().commandStream).isNotNull()
		// Issue #1622: the snapshot the GUI shows comes with the call.
		assertThat(persisted.snapshot?.commandStream, name = "snapshot shown").isNotNull()
		assertThat(persisted.pendingSnapshot, name = "nothing pending").isNull()
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a handed-off write that fails is logged at ERROR with its cause`(
		@TempDir root: Path
	) {
		val context = aiContext(root)
		val delegate = context.scope.get<DispatcherRunRecorder>()
		context.scope.declare<DispatcherRunRecorder>(
			object : DispatcherRunRecorder by delegate {
				override fun finish(cause: RunEndCause): DispatcherRunSnapshot = throw IllegalStateException(FAILURE)
			}
		)
		val logger = LoggerFactory.getLogger(DispatcherRunSummaries::class.java.name) as Logger
		val appender = ListAppender<ILoggingEvent>().also { it.start() }
		logger.addAppender(appender)
		try {
			val pending =
				checkNotNull(
					DispatcherRunSummaries
						.finishAndPersist(
							context.scope,
							RunEndCause.MANUAL_STOP,
							runEndWait = DispatcherRunSummaries.RunEndWait(attempts = 1, intervalMillis = 1)
						).pending
				)
			val failure = runCatching { pending.get(WAIT_SECONDS, TimeUnit.SECONDS) }.exceptionOrNull()

			assertThat(failure?.cause?.message, name = "failure of the pending write").isEqualTo(FAILURE)
			val errors = appender.list.filter { it.level == Level.ERROR }
			assertThat(errors.single().formattedMessage, name = "error logged").contains("after its manual stop failed")
			assertThat(errors.single().throwableProxy?.message, name = "logged cause").isEqualTo(FAILURE)
		} finally {
			logger.detachAppender(appender)
		}
	}

	private companion object {
		const val WAIT_SECONDS = 30L
		const val FAILURE = "finish failed by the test"
	}
}
