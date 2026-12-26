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
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.ThrottlingSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherPacing
import cz.vutbr.fit.interlockSim.dispatcher.PacingSimulationController
import cz.vutbr.fit.interlockSim.testutil.flushEDT
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import javax.swing.SwingUtilities

/**
 * The pacing indicator of the status bar (Issue #1618), headless (not on `AbstractFrameTestBase`, so CI runs it): it
 * shows the dispatcher's paced rate beside the user's speed while the paced rate is the smaller one, and hides
 * otherwise. The user's speed indicator and the stored speed are untouched.
 */
@DisplayName("StatusBar pacing indicator (Issue #1618)")
class StatusBarPacingIndicatorTest {
	private fun pacedController(
		userSpeed: Double,
		p95: Double?
	): PacingSimulationController {
		val throttle = ThrottlingSimulationController(userSpeed, sleeper = {})
		return PacingSimulationController(throttle, throttle, DispatcherPacing({ p95 }, minimumSpeed = 0.1)).also {
			it.throttle(2.0)
		}
	}

	private fun onEdt(block: () -> Unit) {
		SwingUtilities.invokeAndWait(block)
		flushEDT()
	}

	@Test
	fun `a paced rate below the user's speed shows beside the speed and names the p95 it follows`() {
		val statusBar = StatusBar()
		val controller = pacedController(userSpeed = 2.0, p95 = 7.5)

		onEdt {
			statusBar.updateSpeedIndicator(2.0)
			statusBar.updatePacingIndicator(controller)
		}

		assertThat(statusBar.isPacingIndicatorVisible()).isTrue()
		assertThat(statusBar.pacingIndicatorText()).isEqualTo("paced 0.4x by dispatcher")
		assertThat(statusBar.pacingIndicatorToolTip()).contains("7.5 s")
		assertThat(statusBar.speedIndicatorText(), name = "the user's speed stays shown").isEqualTo("Speed: 2.0x")
		assertThat((controller.delegate as ThrottlingSimulationController).speedMultiplier).isEqualTo(2.0)
	}

	@Test
	fun `at the minimum the indicator says so`() {
		val statusBar = StatusBar()

		onEdt { statusBar.updatePacingIndicator(pacedController(userSpeed = 1.0, p95 = 300.0)) }

		assertThat(statusBar.pacingIndicatorText()).isEqualTo("paced at minimum 0.1x by dispatcher")
	}

	@Test
	fun `the indicator hides when the paced rate is not the smaller one, without pacing and after the run`() {
		val statusBar = StatusBar()

		onEdt { statusBar.updatePacingIndicator(pacedController(userSpeed = 0.2, p95 = 7.5)) }
		assertThat(statusBar.isPacingIndicatorVisible(), name = "user slower than the paced rate").isFalse()

		onEdt { statusBar.updatePacingIndicator(pacedController(userSpeed = 1.0, p95 = null)) }
		assertThat(statusBar.isPacingIndicatorVisible(), name = "no latency published yet").isFalse()

		onEdt {
			statusBar.updatePacingIndicator(pacedController(userSpeed = 1.0, p95 = 7.5))
			statusBar.updatePacingIndicator(null)
		}
		assertThat(statusBar.isPacingIndicatorVisible(), name = "after the run").isFalse()
		assertThat(statusBar.pacingIndicatorText()).isEqualTo("")
	}
}
