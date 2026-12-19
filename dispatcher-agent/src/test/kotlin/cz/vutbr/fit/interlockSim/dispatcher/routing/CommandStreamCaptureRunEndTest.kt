/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482, fix round 1, Copilot threads Asm1y and Asm6A): the command stream is frozen at the run end, on the
 * simulation thread, and a finalizer only takes the frozen run.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.BuiltinNetworks
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A [CommandStreamCapture] over the hand-driven routed path of [RoutingHarness] (the test thread is the simulation
 * thread) on an environment that never runs, so the test delivers the run end itself ([CommandStreamCapture.runEnded]).
 *
 * - A manual stop reports STOPPED before `RunEnded`: its finalizer waits on another thread ([awaitClaim]) and gets
 *   the run once the simulation thread froze it, never a live view of the stamps, the log or the queue.
 * - The undrained cycles of the run count a batch the routing thread has taken and not yet posted, and the figure is
 *   frozen at the run end.
 */
class CommandStreamCaptureRunEndTest : DispatcherKoinTestBase() {
	private val header =
		ReplayHeader.running(
			seed = 0L,
			networkXml = BuiltinNetworks.VYHYBNA_XML,
			idleBoundSimSeconds = IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS
		)

	private fun capture(harness: RoutingHarness): CommandStreamCapture =
		CommandStreamCapture(TestFixtures.newShuntingSimulationContext().tracked(), harness.pipeline, header, 60.0)

	/** One cycle of one `approve_train`, routed, posted and drained: one stamp. */
	private fun drainOneCycle(
		harness: RoutingHarness,
		train: String
	) {
		harness.handOver(train)
		assertThat(harness.awaitPosted(), name = "batch of $train posted").isTrue()
		harness.step()
	}

	@Test
	fun `a finalizer that waits from before the run end gets the run frozen by the simulation thread`() {
		RoutingHarness().use { harness ->
			val capture = capture(harness)
			drainOneCycle(harness, "T1")
			val finalizer = CompletableFuture.supplyAsync { capture.awaitClaim(attempts = 600, intervalMillis = 100) }

			assertThat(finalizer.isDone, name = "finalizer done before the run end").isFalse()
			val simulation = Thread(capture::runEnded, "simulation").apply { start() }
			simulation.join(TimeUnit.SECONDS.toMillis(RoutingHarness.AWAIT_SECONDS))
			val claimed = checkNotNull(finalizer.get(RoutingHarness.AWAIT_SECONDS, TimeUnit.SECONDS))
			// The simulation thread goes on after the run end: the claimed run is a frozen copy, not a live view.
			drainOneCycle(harness, "T2")

			assertThat(claimed.generation, name = "generation").isEqualTo(1L)
			assertThat(claimed.commands.size, name = "commands of the frozen run").isEqualTo(1)
			assertThat(
				harness.pipeline.current.stamps
					.stamps()
					.size,
				name = "stamps of the live run"
			).isEqualTo(2)
			assertThat(capture.tryClaim(), name = "a second claim of the same run").isNull()
		}
	}

	/**
	 * Issue #1484 review: an LLM emergency hold with no parent cannot be recorded (a parentless recorded command is
	 * EMERGENCY_SYSTEM's); it ran, so its absence from the stream is said in a WARN instead of staying silent.
	 */
	@Test
	fun `a parentless emergency hold of the LLM is left out of the stream with a warning`() {
		RoutingHarness().use { harness ->
			val capture = capture(harness)
			val emergencyHold = LowLevelCommand.EmergencyHold("T1", ActionAuthor.LLM, 0L)
			harness.pipeline.current.stamps.record(
				CommandCommit(1L, 1L, 1L, 2L, emergencyHold, CommitResult.Held, emergencyPostedTick = 1L),
				parent = null
			)
			val logger = LoggerFactory.getLogger(CommandStreamCapture::class.java) as Logger
			val appender = ListAppender<ILoggingEvent>().apply { start() }
			logger.addAppender(appender)
			try {
				capture.runEnded()
			} finally {
				logger.detachAppender(appender)
			}

			assertThat(checkNotNull(capture.latestRun()).commands, name = "commands of the run").isEmpty()
			val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
			assertThat(warnings.single(), name = "the WARN names the dropped command").contains("EmergencyHold")
		}
	}

	@Test
	fun `a run whose dispatcher mode left AUTO is recorded so and the next run starts AUTO again`() {
		RoutingHarness().use { harness ->
			var auto = true
			val capture =
				CommandStreamCapture(
					TestFixtures.newShuntingSimulationContext().tracked(),
					harness.pipeline,
					header,
					60.0,
					dispatcherModeIsAuto = { auto }
				)
			capture.noteDispatcherMode()
			capture.runEnded()
			val allAuto = checkNotNull(capture.latestRun())
			auto = false
			capture.noteDispatcherMode()
			auto = true
			capture.noteDispatcherMode()
			capture.runEnded()
			val leftAuto = checkNotNull(capture.latestRun())
			capture.runEnded()
			val nextRun = checkNotNull(capture.latestRun())

			assertThat(allAuto.dispatcherModeAlwaysAuto, name = "all-AUTO run").isTrue()
			assertThat(leftAuto.dispatcherModeAlwaysAuto, name = "run that left AUTO").isFalse()
			assertThat(leftAuto.recording(null).dispatcherModeAlwaysAuto, name = "its recording").isEqualTo(false)
			assertThat(nextRun.dispatcherModeAlwaysAuto, name = "next run").isTrue()
		}
	}

	@Test
	fun `a signalled run end is claimed without waiting out the attempts`() {
		RoutingHarness().use { harness ->
			val capture = capture(harness)
			// One wait far longer than the future's bound below: only the signal can end it in time.
			val finalizer = CompletableFuture.supplyAsync { capture.awaitClaim(attempts = 1, intervalMillis = LONG_WAIT) }

			capture.runEnded()
			val claimed = finalizer.get(RoutingHarness.AWAIT_SECONDS, TimeUnit.SECONDS)

			assertThat(claimed?.generation, name = "claimed run").isEqualTo(1L)
		}
	}

	@Test
	fun `the end of a skipped run does not use up the wait for the next one`() {
		RoutingHarness().use { harness ->
			val capture = capture(harness)
			assertThat(capture.awaitClaim(attempts = 1, intervalMillis = 1), name = "claim before any run end").isNull()
			val finalizer = CompletableFuture.supplyAsync { capture.awaitClaim(attempts = 1, intervalMillis = LONG_WAIT) }

			// The late end of the run given up above signals the waiter but has nothing to claim; the next one does.
			capture.runEnded()
			capture.runEnded()
			val claimed = finalizer.get(RoutingHarness.AWAIT_SECONDS, TimeUnit.SECONDS)

			assertThat(claimed?.generation, name = "claimed run").isEqualTo(2L)
		}
	}

	@Test
	fun `a run end that comes after the finalizer gave up is never claimed for the next run`() {
		RoutingHarness().use { harness ->
			val capture = capture(harness)

			assertThat(capture.awaitClaim(attempts = 1, intervalMillis = 1), name = "claim before any run end").isNull()
			capture.runEnded()
			val late = capture.tryClaim()
			capture.runEnded()
			val next = capture.tryClaim()

			assertThat(late, name = "the late run end of the abandoned run").isNull()
			assertThat(next?.generation, name = "the next run").isEqualTo(2L)
		}
	}

	@Test
	fun `a cycle the routing thread holds between take and post is undrained and frozen at the run end`() {
		val inHand = CountDownLatch(1)
		val release = CountDownLatch(1)
		val hooks =
			object : RoutingThreadHooks {
				override fun beforePost(batch: LowLevelBatch) {
					inHand.countDown()
					RoutingHarness.await(release)
				}
			}
		RoutingHarness(hooks).use { harness ->
			val capture = capture(harness)
			val run = harness.pipeline.current
			harness.handOver("T1")
			assertThat(RoutingHarness.await(inHand), name = "batch in the routing thread's hands").isTrue()

			val inFlight = run.undrainedCycles()
			capture.runEnded()
			release.countDown()
			assertThat(harness.awaitPosted(), name = "batch posted after the run end").isTrue()
			val queued = run.undrainedCycles()
			harness.step()

			assertThat(inFlight, name = "undrained with the batch in hand").isEqualTo(1L)
			assertThat(checkNotNull(capture.latestRun()).undrainedCycles, name = "frozen at the run end").isEqualTo(1L)
			assertThat(queued, name = "undrained with the batch queued").isEqualTo(1L)
			assertThat(run.undrainedCycles(), name = "undrained after the drain").isEqualTo(0L)
			assertThat(checkNotNull(capture.latestRun()).undrainedCycles, name = "still frozen").isEqualTo(1L)
		}
	}

	@Test
	fun `a cycle handed over and not yet taken is undrained too`() {
		val firstTaken = CountDownLatch(1)
		val release = CountDownLatch(1)
		val hooks =
			object : RoutingThreadHooks {
				override fun beforeTranslate(batch: HighLevelCycleBatch) {
					firstTaken.countDown()
					RoutingHarness.await(release)
				}
			}
		RoutingHarness(hooks).use { harness ->
			val run = harness.pipeline.current
			harness.handOver("T1")
			assertThat(RoutingHarness.await(firstTaken), name = "first batch taken").isTrue()
			harness.handOver("T2")

			val undrained = run.undrainedCycles()
			release.countDown()

			assertThat(undrained, name = "one in hand and one waiting").isEqualTo(2L)
		}
	}

	@Test
	fun `a batch dropped in the routing thread's hands by the close stays undrained`() {
		val inHand = CountDownLatch(1)
		val hooks =
			object : RoutingThreadHooks {
				override fun beforePost(batch: LowLevelBatch) {
					inHand.countDown()
					// Blocks until the close interrupts it.
					CountDownLatch(1).await()
				}
			}
		val harness = RoutingHarness(hooks)
		val run = harness.pipeline.current
		harness.handOver("T1")
		assertThat(RoutingHarness.await(inHand), name = "batch in the routing thread's hands").isTrue()

		harness.close()

		assertThat(run.routingThread.isAlive, name = "routing thread alive after the close").isFalse()
		assertThat(run.undrainedCycles(), name = "undrained after the close").isEqualTo(1L)
		assertThat(run.queue.pendingBatches(), name = "batches queued").isEqualTo(0)
	}

	private companion object {
		/** A wait no passing run reaches: longer than every bound the tests wait with. */
		const val LONG_WAIT: Long = 120_000L
	}
}
