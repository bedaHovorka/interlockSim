/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Unit tests for StatusBar GUI component
	Phase 4: GUI and Simulation Tests - 2026
*/

package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.PROGRAM_NAME
import cz.vutbr.fit.interlockSim.objects.core.ContextChangeEvent
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.objects.tracks.SimpleTrackBlock
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_SECONDS
import cz.vutbr.fit.interlockSim.testutil.HOLD_GUARD_SECONDS
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.flushEDT
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.koin.core.module.Module
import java.awt.Component
import java.awt.event.MouseEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/**
 * Tests for StatusBar GUI component.
 *
 * Tests status bar initialization, mouse motion listener registration,
 * status message display, and property change handling.
 *
 * These tests use MockK for mocking Swing components and StatusProducer.
 */
@DisplayName("StatusBar")
class StatusBarTest : KoinTestBase() {
	private lateinit var statusBar: StatusBar

	override fun getTestModule(): Module = testModuleFull

	@BeforeEach
	fun setUp() {
		statusBar = StatusBar()
	}

	@Test
	@DisplayName("status bar initializes with welcome message")
	fun statusBarInitializesWithWelcomeMessage() {
		// Verify initial text contains program name
		assertThat(statusBar.text).contains(PROGRAM_NAME)
	}

	@Test
	@DisplayName("a second temporary message does not bring the first one back (#1956)")
	fun secondTemporaryMessageDoesNotBringTheFirstOneBack() {
		SwingUtilities.invokeAndWait {
			statusBar.text = "before"
			statusBar.showTemporaryMessage("first", 60_000)
			statusBar.showTemporaryMessage("second", 1)
		}
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HANG_GUARD_SECONDS)
		while (statusBar.text == "second" && System.nanoTime() < deadline) Thread.sleep(5)

		assertThat(statusBar.text).isEqualTo("before")
	}

	@Test
	@DisplayName("a report naming a track block does not show the block's internal text (#1990)")
	fun trackBlockInternalsAreNotShown() {
		// The block's own text, so the test follows a change of it. The ends name themselves with brackets, as real ones do.
		val end1 = mockk<PathSeparator> { every { this@mockk.toString() } returns "Dynamic[A]" }
		val end2 = mockk<PathSeparator> { every { this@mockk.toString() } returns "Dynamic[B]" }
		val block = DynamicTrackBlock(SimpleTrackBlock(end1, end2, 100.0, 30.0, 30.0), mockk(), mockk())

		SwingUtilities.invokeAndWait {
			statusBar.propertyChange(ContextChangeEvent("NODE_EVENTS", null, "5.0 Dynamic[In] Path reserved for $block"))
		}

		assertThat(statusBar.text).isEqualTo("5.0 Dynamic[In] Path reserved for track block")
	}

	@Test
	@DisplayName("status bar has correct preferred size")
	fun statusBarHasCorrectPreferredSize() {
		// Verify preferred size is set
		assertThat(statusBar.preferredSize.width).isEqualTo(100)
		assertThat(statusBar.preferredSize.height).isEqualTo(25)
	}

	@Test
	@DisplayName("registers status producer mouse listener")
	fun registersStatusProducerMouseListener() {
		// Create mock producer that is also a Component
		val mockProducer = mockk<TestStatusProducer>(relaxed = true)

		// Register producer
		statusBar.registerProducer(mockProducer)

		// Verify mouse motion listener was added (exactly once)
		verify(exactly = 1) { mockProducer.addMouseMotionListener(any()) }
	}

	@Test
	@DisplayName("unregisters status producer mouse listener")
	fun unregistersStatusProducerMouseListener() {
		// Create mock producer that is also a Component
		val mockProducer = mockk<TestStatusProducer>(relaxed = true)

		// Register then unregister producer
		statusBar.registerProducer(mockProducer)
		statusBar.unregisterProducer(mockProducer)

		// Verify mouse motion listener was added and then removed
		verify(exactly = 1) { mockProducer.addMouseMotionListener(any()) }
		verify(exactly = 1) { mockProducer.removeMouseMotionListener(any()) }
	}

	@Test
	@DisplayName("updates status on mouse move from producer")
	fun updatesStatusOnMouseMoveFromProducer() {
		// Create a real producer that can handle mouse events
		val producer = TestStatusProducerImpl()

		// Register producer
		statusBar.registerProducer(producer)

		// Simulate mouse move
		val mouseEvent =
			MouseEvent(
				producer,
				MouseEvent.MOUSE_MOVED,
				System.currentTimeMillis(),
				0,
				10,
				20,
				0,
				false
			)

		// Trigger mouse moved event
		producer.fireMouseMove(mouseEvent)

		// Verify status bar text was updated
		assertThat(statusBar.text).isEqualTo("Test status: 10, 20")
	}

	@Test
	@DisplayName("handles property change with CharSequence value")
	fun handlesPropertyChangeWithCharSequenceValue() {
		val event = ContextChangeEvent("status", "old", "New status message")
		statusBar.propertyChange(event)
		flushEDT()
		assertThat(statusBar.text).isEqualTo("New status message")
	}

	@Test
	@DisplayName("handles property change with non-CharSequence value")
	fun handlesPropertyChangeWithNonCharSequenceValue() {
		val event = ContextChangeEvent("status", null, 12345)
		statusBar.propertyChange(event)
		flushEDT()
		assertThat(statusBar.text).isEqualTo("12345")
	}

	@Test
	@DisplayName("handles property change with null value")
	fun handlesPropertyChangeWithNullValue() {
		statusBar.text = "Initial text"
		val event = ContextChangeEvent("status", "old", null)
		statusBar.propertyChange(event)
		flushEDT()
		assertThat(statusBar.text).isEqualTo("Initial text")
	}

	@Test
	@DisplayName("updateSpeedIndicator shows speed text when multiplier is not 1.0x")
	fun updateSpeedIndicatorShowsSpeedText() {
		// updateSpeedIndicator uses invokeIfNeeded; flush is still needed when not on EDT
		statusBar.updateSpeedIndicator(2.0)
		flushEDT()

		assertThat(statusBar.speedIndicatorText()).isEqualTo("Speed: 2.0x")
		assertThat(statusBar.isSpeedIndicatorVisible()).isTrue()
		// Main status text must NOT be affected
		assertThat(statusBar.text).contains(PROGRAM_NAME)
	}

	@Test
	@DisplayName("updateSpeedIndicator hides speed indicator at default speed (1.0x)")
	fun updateSpeedIndicatorHidesAtDefaultSpeed() {
		// First show at non-default speed, then reset
		statusBar.updateSpeedIndicator(3.0)
		flushEDT()

		statusBar.updateSpeedIndicator(1.0)
		flushEDT()

		assertThat(statusBar.isSpeedIndicatorVisible()).isFalse()
		// Stale text must be cleared so it cannot reappear later
		assertThat(statusBar.speedIndicatorText()).isEqualTo("")
	}

	@Test
	@DisplayName("propertyChange from non-EDT thread defers label update via invokeLater")
	fun propertyChangeFromNonEdtDefersUpdate() {
		assertThat(SwingUtilities.isEventDispatchThread()).isFalse()
		val initialText = statusBar.text

		// Block the EDT so the invokeLater posted by propertyChange cannot execute yet.
		val edtBlocker = CountDownLatch(1)
		SwingUtilities.invokeLater { edtBlocker.await(HOLD_GUARD_SECONDS, TimeUnit.SECONDS) }

		try {
			val event = ContextChangeEvent("status", null, "background update")
			statusBar.propertyChange(event)

			// EDT is blocked → invokeLater is queued but cannot execute → label holds old text.
			assertThat(statusBar.text).isEqualTo(initialText)
		} finally {
			// Release EDT, also after a failure.
			edtBlocker.countDown()
		}
		// Flush so the queued update runs.
		flushEDT()
		assertThat(statusBar.text).isEqualTo("background update")
	}

	@Test
	@DisplayName("updateSpeedIndicator formats multiplier with Locale.ROOT (dot separator)")
	fun updateSpeedIndicatorFormatsMultiplier() {
		statusBar.updateSpeedIndicator(0.5)
		flushEDT()

		// Must use '.' decimal separator regardless of JVM default locale
		assertThat(statusBar.speedIndicatorText()).isEqualTo("Speed: 0.5x")
	}

	/**
	 * Test implementation of StatusProducer as a Component.
	 * This allows us to test the actual mouse listener behavior.
	 */
	private inner class TestStatusProducerImpl :
		Component(),
		StatusProducer {
		override fun getStatus(e: MouseEvent): String = "Test status: ${e.x}, ${e.y}"

		fun fireMouseMove(e: MouseEvent) {
			// Get all mouse motion listeners and fire event
			mouseMotionListeners.forEach { listener ->
				listener.mouseMoved(e)
			}
		}
	}

	/**
	 * Mock interface for testing that extends both Component and StatusProducer.
	 * MockK requires concrete types to mock both interfaces together.
	 */
	private abstract class TestStatusProducer :
		Component(),
		StatusProducer
}
