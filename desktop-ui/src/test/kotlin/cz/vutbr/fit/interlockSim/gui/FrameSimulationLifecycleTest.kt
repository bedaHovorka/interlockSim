/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Integration tests for Frame simulation lifecycle (Issue #189)
	Tests require a non-headless display — skipped automatically in CI.
*/

package cz.vutbr.fit.interlockSim.gui

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.PROGRAM_FULL_NAME
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContext.ReportType
import cz.vutbr.fit.interlockSim.gui.animation.AnimationController
import cz.vutbr.fit.interlockSim.gui.animation.EventTimelinePanel
import cz.vutbr.fit.interlockSim.gui.conflict.ConflictResolutionPanel
import cz.vutbr.fit.interlockSim.objects.core.ContextChangeEvent
import cz.vutbr.fit.interlockSim.objects.core.ContextPropertyChangeListener
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.sim.SimulationEvent
import cz.vutbr.fit.interlockSim.sim.conflict.ConflictDetectedEvent
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_MILLIS
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_SECONDS
import cz.vutbr.fit.interlockSim.testutil.createMockShuntingContext
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.awt.Component
import java.awt.Container
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JLabel
import javax.swing.JTextArea
import javax.swing.SwingUtilities

/**
 * Integration tests for the Frame simulation lifecycle (Issue #189).
 *
 * Verifies that [Frame.startSimulation], [Frame.stopSimulation], and [Frame.setContext]
 * interact correctly with [SimulationController] to produce correct UI state transitions.
 *
 * These tests extend [AbstractFrameTestBase]:
 * - Tagged as `@Tag("integration-test")` — run via `./gradlew integrationTest`
 * - Skipped automatically in headless CI environments (no X11 display)
 * - Frame instances are disposed automatically via [AbstractFrameTestBase.tearDown]
 *
 * Tests cover:
 * 1. [Frame.setContext] switches to simulation mode with Stop button disabled
 * 2. [Frame.startSimulation] starts runner and enables Stop button
 * 3. [Frame.stopSimulation] stops runner and disables Stop button
 * 4. [Frame.setContext] while simulation is running stops the previous simulation
 * 5. [Frame.stopSimulation] is a no-op when no simulation is running
 * 6. [Frame.modificationTracker] `setCurrentFile` updates window title (mirrors edit mode)
 *
 * @see AbstractFrameTestBase
 * @see SimulationController
 * @see SimulationControllerTest for headless unit tests
 */
@DisplayName("Frame Simulation Lifecycle")
class FrameSimulationLifecycleTest : AbstractFrameTestBase() {
	private lateinit var frame: Frame

	@BeforeEach
	override fun setUp() {
		super.setUp() // checks for headless; skips test if no display
		runOnEDT {
			frame = Frame()
			frames.add(frame) // registered for auto-disposal in tearDown()
		}
	}

	@AfterEach
	override fun tearDown() {
		// Guard against setUp() being aborted by the headless assumption check
		// (frame would not be initialized in that case)
		if (this::frame.isInitialized) {
			frame.stopSimulationAndAwaitStopped()
		}
		super.tearDown()
	}

	// ── setContext(SimulationContext) ─────────────────────────────────────────

	@Test
	@DisplayName("setContext(SimulationContext) switches to simulation mode, Stop button disabled")
	fun setContextSwitchesToSimulationMode() {
		val context = createMockShuntingContext()

		runOnEDT {
			frame.setContext(context)
			// Stop button starts disabled — only enabled after startSimulation()
			assertThat(frame.simulationController.isRunning()).isFalse()
		}

		context.close()
	}

	// ── startSimulation ───────────────────────────────────────────────────────

	@Test
	@DisplayName("startSimulation starts the simulation runner")
	fun startSimulationStartsRunner() {
		val runStarted = CountDownLatch(1)
		val context = createMockShuntingContext()
		context.addPropertyChangeListener { _ -> runStarted.countDown() }

		runOnEDT {
			frame.setContext(context)
			frame.startSimulation()
		}

		// Wait for simulation runner to spin up via property-change notification
		assertThat(runStarted.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)).isTrue()

		// Key assertion: startSimulation() must not throw; simulation either running
		// or completed naturally — both are valid for a quick mock context
		frame.stopSimulationAndAwaitStopped()
		context.close()
	}

	@Test
	@DisplayName("a Start after Stop runs a fresh context built from the kept recipe (#1585 R43)")
	fun startAfterStopRunsAFreshContextFromTheRecipe() {
		val first = createMockShuntingContext()
		val built = CopyOnWriteArrayList<SimulationContext>()
		// The mock's run returns at once, so the runner may be gone before it is read: the built context's own run
		// event says it was the one started (Issue #1585 PR 2: the read of runner.simulationContext was racy).
		val builtRan = CountDownLatch(1)
		val recipe =
			RunRecipe {
				createMockShuntingContext().also {
					it.addPropertyChangeListener { _ -> builtRan.countDown() }
					built += it
				}
			}

		runOnEDT {
			frame.setContext(first)
			frame.startSimulation(null, recipe)
		}
		// Issue #1586: the Start after Stop waits for the stopped run's STOPPED.
		frame.stopSimulationAndAwaitStopped()
		runOnEDT { frame.startSimulation() }

		assertThat(builtRan.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), name = "the built context ran").isTrue()
		assertThat(built.size, name = "contexts built by the recipe").isEqualTo(1)
		frame.stopSimulationAndAwaitStopped()
		built.forEach { it.close() }
	}

	@Test
	@DisplayName("Simulation > Start again after Stop runs a fresh context built from the kept recipe (#1585 F4)")
	fun startAgainAfterStopRunsAFreshContextFromTheRecipe() {
		val first = createMockShuntingContext()
		val built = CopyOnWriteArrayList<SimulationContext>()
		val builtRan = CountDownLatch(1)
		val recipe =
			RunRecipe {
				createMockShuntingContext().also {
					it.addPropertyChangeListener { _ -> builtRan.countDown() }
					built += it
				}
			}

		runOnEDT {
			frame.setContext(first)
			frame.startSimulation("run", recipe)
		}
		frame.stopSimulationAndAwaitStopped()
		runOnEDT { frame.startAgain() }

		assertThat(builtRan.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), name = "the built context ran").isTrue()
		assertThat(built.size, name = "contexts built by the recipe").isEqualTo(1)
		frame.stopSimulationAndAwaitStopped()
		built.forEach { it.close() }
	}

	/**
	 * The recipe of a file run parses XML (`MenuBar.loadSimulationContext`, off-EDT by contract), so Start again builds
	 * the fresh context in a worker and installs it on the EDT (#1585 review).
	 */
	@Test
	@DisplayName("Simulation > Start again builds the fresh context off the EDT (#1585 review)")
	fun startAgainBuildsTheFreshContextOffTheEdt() {
		val first = createMockShuntingContext()
		val builtOnEdt = CopyOnWriteArrayList<Boolean>()
		val builtRan = CountDownLatch(1)
		val built = CopyOnWriteArrayList<SimulationContext>()
		val recipe =
			RunRecipe {
				builtOnEdt += SwingUtilities.isEventDispatchThread()
				createMockShuntingContext().also {
					it.addPropertyChangeListener { _ -> builtRan.countDown() }
					built += it
				}
			}

		runOnEDT {
			frame.setContext(first)
			frame.startSimulation("run", recipe)
		}
		frame.stopSimulationAndAwaitStopped()
		runOnEDT { frame.startAgain() }

		assertThat(builtRan.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), name = "the built context ran").isTrue()
		assertThat(builtOnEdt.toList(), name = "recipe calls on the EDT").isEqualTo(listOf(false))
		runOnEDT {
			assertThat(frame.shownSimulationContext, name = "shown context").isEqualTo(built.single())
		}
		frame.stopSimulationAndAwaitStopped()
		built.forEach { it.close() }
	}

	@Test
	@DisplayName("Simulation > Start again of a failing recipe keeps the shown context and reports the failure")
	fun startAgainOfAFailingRecipeKeepsTheShownContext() {
		val first = createMockShuntingContext()
		val reported = CopyOnWriteArrayList<Throwable>()
		val failureShown = CountDownLatch(1)
		val recipe = RunRecipe { throw IllegalStateException("broken network file") }

		runOnEDT {
			frame.showStartFailure = { e ->
				reported += e
				failureShown.countDown()
			}
			frame.setContext(first)
			frame.startSimulation("run", recipe)
		}
		frame.stopSimulationAndAwaitStopped()
		runOnEDT { frame.startAgain() }

		assertThat(failureShown.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), name = "the failure was reported").isTrue()
		assertThat(reported.single().message, name = "reported failure").isEqualTo("broken network file")
		runOnEDT {
			assertThat(frame.shownSimulationContext, name = "shown context").isEqualTo(first)
		}
	}

	@Test
	@DisplayName("a Start after Stop whose recipe throws keeps the shown context and reports the failure")
	fun startAfterStopOfAFailingRecipeKeepsTheShownContext() {
		val first = createMockShuntingContext()
		val reported = CopyOnWriteArrayList<Throwable>()
		val recipe = RunRecipe { throw IllegalStateException("broken network file") }

		runOnEDT {
			frame.showStartFailure = { reported += it }
			frame.setContext(first)
			frame.startSimulation("run", recipe)
		}
		frame.stopSimulationAndAwaitStopped()
		runOnEDT {
			frame.startSimulation()

			assertThat(reported.single().message, name = "reported failure").isEqualTo("broken network file")
			assertThat(frame.shownSimulationContext, name = "shown context").isEqualTo(first)
		}
	}

	/**
	 * #1673 review: the run is registered (its context and the run in flight) in the RUNNING callback, which runs on
	 * the EDT inside the start before the monitor thread exists. A run that returns at once can no longer have its
	 * monitor clear the runner before the registration, which left the clock and the animation running after STOPPED.
	 */
	@Test
	@DisplayName("a run that returns at once is registered, and its STOPPED stops the clock and ends the run in flight")
	fun aRunThatReturnsAtOnceIsStoppedCleanly() {
		val context = createMockShuntingContext()
		var inFlightAtStart = false

		runOnEDT {
			frame.setContext(context)
			frame.startSimulation("run")
			// Still inside this EDT event: the STOPPED handler cannot have run yet.
			inFlightAtStart = frame.runInFlight
		}
		frame.awaitRunStopped()
		awaitTrueWithin(
			"the monitor did not clear the runner after the run's STOPPED",
			RUNNER_CLEAR_BOUND_MILLIS
		) { frame.simulationController.runner == null }
		runOnEDT {
			assertThat(frame.runInFlight, name = "run in flight after STOPPED").isFalse()
			assertThat(frame.clockUpdating, name = "clock timer after STOPPED").isFalse()
		}
		assertThat(inFlightAtStart, name = "run in flight right after the start").isTrue()
	}

	// ── a start that fails after the run began (#2015) ────────────────────────

	@Test
	@DisplayName("a failure while the window shows RUNNING does not leave a run in flight (#2015)")
	fun aFailingRunningDisplayDoesNotLeaveTheWindowWaiting() {
		val first = createMockShuntingContext()
		runOnEDT {
			frame.setContext(first)
			val label =
				frame.controlPanel.components
					.filterIsInstance<JLabel>()
					.first { it.text.startsWith("Status:") }
			var failed = false
			label.addPropertyChangeListener("text") {
				if (!failed && (it.newValue as String).contains("Running")) {
					failed = true
					throw AssertionError("status display failed")
				}
			}
			assertFailure { frame.startSimulation("run") }.isInstanceOf(AssertionError::class)
		}

		frame.awaitRunStopped()
		awaitTrueWithin("the monitor did not clear the runner", RUNNER_CLEAR_BOUND_MILLIS) {
			frame.simulationController.runner == null
		}
		val second = createMockShuntingContext()
		val ran = CountDownLatch(1)
		second.addPropertyChangeListener { _ -> ran.countDown() }
		runOnEDT {
			frame.setContext(second)
			frame.startSimulation("run")
		}
		assertThat(ran.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), name = "the later run ran").isTrue()
		frame.stopSimulationAndAwaitStopped()
	}

	@Test
	@DisplayName("a start that fails before the run thread is reported and Start again stays enabled (#2015)")
	fun aFailedStartIsReportedAndCanBeStartedAgain() {
		assertFailedStartCanBeRepeated(IllegalStateException("no thread"))
	}

	@Test
	@DisplayName("an Error before the run thread leaves Start again enabled (#2015)")
	fun aStartThatThrowsAnErrorCanBeStartedAgain() {
		assertFailedStartCanBeRepeated(AssertionError("no thread"))
	}

	/** Starts a context whose scope throws [failure] inside [SimulationRunner.start], then checks the window. */
	private fun assertFailedStartCanBeRepeated(failure: Throwable) {
		val mockContext = createMockShuntingContext()
		val context =
			object : SimulationContext by mockContext {
				override val scope
					get() =
						if (Throwable().stackTrace.any { it.className == SimulationRunner::class.java.name }) {
							throw failure
						} else {
							mockContext.scope
						}
			}
		val reported = CopyOnWriteArrayList<Throwable>()

		runOnEDT {
			frame.showStartFailure = { reported += it }
			frame.setContext(context)
			val thrown = runCatching { frame.startSimulation("run") { createMockShuntingContext() } }.exceptionOrNull()

			assertThat(frame.runInFlight, name = "run in flight").isFalse()
			assertThat((frame.jMenuBar as MenuBar).startAgainEnabled, name = "Start again enabled").isTrue()
			if (failure is Exception) {
				assertThat(reported.toList(), name = "reported").containsExactly(failure)
			} else {
				assertThat(thrown, name = "the Error reaches the caller").isEqualTo(failure)
			}
		}
		mockContext.close()
	}

	// ── the Timeline after a restart (#2015) ──────────────────────────────────

	@Test
	@DisplayName("a newly shown simulation context starts with an empty Timeline (#2015)")
	fun aNewContextStartsWithAnEmptyTimeline() {
		runOnEDT {
			frame.setContext(createMockShuntingContext())
			timeline().addEvent(oldRow())

			frame.setContext(createMockShuntingContext())

			assertThat(timelineText(), name = "Timeline").doesNotContain(OLD_ROW)
		}
	}

	@Test
	@DisplayName("a run started again on the shown context starts with an empty Timeline (#2015)")
	fun aRunStartedAgainStartsWithAnEmptyTimeline() {
		val context = createMockShuntingContext()
		runOnEDT {
			frame.setContext(context)
			frame.startSimulation("run")
		}
		frame.stopSimulationAndAwaitStopped()
		runOnEDT {
			timeline().addEvent(oldRow())

			frame.startSimulation("run")

			assertThat(timelineText(), name = "Timeline").doesNotContain(OLD_ROW)
		}
		frame.stopSimulationAndAwaitStopped()
	}

	@Test
	@DisplayName("an event still queued for a replaced run does not reach the Timeline (#2015)")
	fun aQueuedEventOfAReplacedRunIsDropped() {
		val mockContext = createMockShuntingContext()
		val listeners = CopyOnWriteArrayList<ContextPropertyChangeListener>()
		val old =
			object : SimulationContext by mockContext {
				override fun addPropertyChangeListener(listener: ContextPropertyChangeListener) {
					listeners += listener
					mockContext.addPropertyChangeListener(listener)
				}
			}

		runOnEDT {
			frame.setContext(old)
			val animation = listeners.filterIsInstance<AnimationController>().single()
			// The run's thread reports while the EDT is busy: the row is queued behind this block.
			val report = ContextChangeEvent(ReportType.entries.first().name, null, "1.0 Train $OLD_ROW")
			Thread { animation.propertyChange(report) }.apply {
				start()
				join(HANG_GUARD_MILLIS)
			}
			frame.setContext(createMockShuntingContext())
		}

		runOnEDT { assertThat(timelineText(), name = "Timeline").doesNotContain(OLD_ROW) }
		mockContext.close()
	}

	private fun oldRow() = SimulationEvent(1.0, ReportType.entries.first(), "Train", OLD_ROW)

	private fun timeline(): EventTimelinePanel =
		descendants(frame.bottomTabs).filterIsInstance<EventTimelinePanel>().single()

	private fun timelineText(): String = descendants(timeline()).filterIsInstance<JTextArea>().single().text

	private fun descendants(root: Container): List<Component> =
		root.components.flatMap { listOf(it) + if (it is Container) descendants(it) else emptyList() }

	// ── Goal 9 SP5 suggestions, without the SC3 + SC4 recording (Issue #1454) ──

	/**
	 * Until Issue #1454 this case pinned that startSimulation wired the operator-Apply callback to
	 * the scoped preference stores (Goal 9 SC3 + SC4). The stores and the callback are gone: the
	 * run still turns each [ConflictDetectedEvent] into suggestions on the panel through the
	 * scoped resolver, and Apply stays disabled, so nothing is recorded.
	 */
	@Test
	@DisplayName("startSimulation shows conflict suggestions on the panel and records nothing (Apply disabled)")
	fun startSimulationShowsConflictSuggestionsAndRecordsNothing() {
		val mockContext = createMockShuntingContext()
		var conflictListener: ((ConflictDetectedEvent) -> Unit)? = null
		val context =
			object : SimulationContext by mockContext {
				override fun onConflictDetectedEvent(listener: (ConflictDetectedEvent) -> Unit) {
					conflictListener = listener
					mockContext.onConflictDetectedEvent(listener)
				}
			}

		runOnEDT {
			frame.setContext(context)
			frame.startSimulation()
		}

		// startSimulation registers the conflict listener; deliver one conflict as the run would.
		val listener = conflictListener
		assertThat(listener).isNotNull()
		val block =
			mockk<DynamicTrackBlock>(relaxed = true) {
				every { name } returns "Block-7"
			}
		listener!!.invoke(ConflictDetectedEvent(block, "Train-A", "Train-B", 12.5))

		runOnEDT {
			val panel = frame.conflictResolutionPanel
			assertThat(panel.isVisible).isTrue()
			assertThat(panel.listModel.hasNoResolutions).isFalse()
			assertThat(panel.applyButton.isEnabled).isFalse()
			assertThat(panel.applyButton.toolTipText).isEqualTo(ConflictResolutionPanel.APPLY_DISABLED_TOOLTIP)
		}

		frame.stopSimulationAndAwaitStopped()
		mockContext.close()
	}

	// ── stopSimulation ────────────────────────────────────────────────────────

	@Test
	@DisplayName("stopSimulation stops a running simulation and marks as not running")
	fun stopSimulationStopsRunner() {
		val started = CountDownLatch(1)
		val context = createMockShuntingContext()

		// Hook into context to know when simulation is running
		context.addPropertyChangeListener { _ -> started.countDown() }

		runOnEDT {
			frame.setContext(context)
			frame.startSimulation()
		}

		// Simulation may start quickly; either way proceed to stop
		assertThat(started.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)).isTrue()

		// Issue #1586: the run ends after stopSimulation() returned; its STOPPED marks it not running.
		frame.stopSimulationAndAwaitStopped()
		runOnEDT { assertThat(frame.simulationController.isRunning()).isFalse() }

		context.close()
	}

	// ── setContext while running ──────────────────────────────────────────────

	@Test
	@DisplayName("setContext while simulation is running stops the previous simulation")
	fun setContextWhileRunningStopsPreviousSimulation() {
		val context1 = createMockShuntingContext()
		val context2 = createMockShuntingContext()

		val run1Started = CountDownLatch(1)
		context1.addPropertyChangeListener { _ -> run1Started.countDown() }

		runOnEDT {
			frame.setContext(context1)
			frame.startSimulation()
		}

		// Wait for first simulation to actually start before switching context
		assertThat(run1Started.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)).isTrue()

		runOnEDT {
			// setContext calls stopSimulation() internally before switching
			frame.setContext(context2)
		}
		// After context switch, previous simulation must be stopped (Issue #1586: once its STOPPED came)
		frame.awaitRunStopped()
		runOnEDT { assertThat(frame.simulationController.isRunning()).isFalse() }

		frame.stopSimulationAndAwaitStopped()
		context1.close()
		context2.close()
	}

	// ── stopSimulation no-op ──────────────────────────────────────────────────

	@Test
	@DisplayName("stopSimulation is a no-op when no simulation is running")
	fun stopSimulationIsNoopWhenNotRunning() {
		runOnEDT {
			// Should not throw when called without a running simulation
			frame.stopSimulation()
			assertThat(frame.simulationController.isRunning()).isFalse()
		}
	}

	// ── window title (mirrors edit-mode file marker) ──────────────────────────

	@Test
	@DisplayName("modificationTracker setCurrentFile updates window title like edit mode")
	fun modificationTrackerSetCurrentFileUpdatesTitle() {
		val file = File("vyhybna.xml")
		runOnEDT {
			frame.modificationTracker.setCurrentFile(file)
			// Title should now contain the filename
			assertThat(frame.title).contains("vyhybna.xml")
			assertThat(frame.title).isNotEqualTo(PROGRAM_FULL_NAME)
		}
	}

	@Test
	@DisplayName("Simulation Start from a file names the file in the title and leaves the tracker empty (#1990)")
	fun startFromFileNamesTheFileInTheTitle() {
		val context = createMockShuntingContext()
		runOnEDT {
			startSimulationFromFile(frame, context, File("dir", "vyhybna.xml"), RunRecipe { createMockShuntingContext() })
		}
		try {
			runOnEDT {
				assertThat(frame.title).isEqualTo("$PROGRAM_FULL_NAME - vyhybna.xml")
				assertThat(frame.modificationTracker.getCurrentFile()).isNull()
				assertThat(frame.modificationTracker.isDirty()).isFalse()
			}
		} finally {
			frame.stopSimulationAndAwaitStopped()
		}
		// A second Start runs a fresh context of the same file, which keeps the name.
		runOnEDT { frame.startSimulation() }
		try {
			runOnEDT { assertThat(frame.title, name = "second start").isEqualTo("$PROGRAM_FULL_NAME - vyhybna.xml") }
		} finally {
			frame.stopSimulationAndAwaitStopped()
		}
		runOnEDT {
			frame.setContext(createMockShuntingContext())
			assertThat(frame.title, name = "after another context").isEqualTo(PROGRAM_FULL_NAME)
		}
	}

	@Test
	@DisplayName("Simulation > Start again keeps the file in the title (#1990)")
	fun startAgainKeepsTheFileInTheTitle() {
		val built = CopyOnWriteArrayList<SimulationContext>()
		val builtRan = CountDownLatch(1)
		val recipe =
			RunRecipe {
				createMockShuntingContext().also {
					it.addPropertyChangeListener { _ -> builtRan.countDown() }
					built += it
				}
			}
		runOnEDT {
			startSimulationFromFile(frame, createMockShuntingContext(), File("dir", "vyhybna.xml"), recipe)
		}
		frame.stopSimulationAndAwaitStopped()
		runOnEDT { frame.startAgain() }

		assertThat(builtRan.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), name = "the built context ran").isTrue()
		runOnEDT { assertThat(frame.title).isEqualTo("$PROGRAM_FULL_NAME - vyhybna.xml") }
		frame.stopSimulationAndAwaitStopped()
		built.forEach { it.close() }
	}
}

/** The message of a Timeline row that a restart must take away. */
private const val OLD_ROW = "OLD-ROW"

/** Bound on the wait for the monitor to clear a reported STOPPED; a guard, never a duration under test. */
private const val RUNNER_CLEAR_BOUND_MILLIS = HANG_GUARD_MILLIS
