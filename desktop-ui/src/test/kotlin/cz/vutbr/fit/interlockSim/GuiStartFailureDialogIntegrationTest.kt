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
import assertk.assertions.isFalse
import cz.vutbr.fit.interlockSim.gui.AbstractFrameTestBase
import cz.vutbr.fit.interlockSim.testutil.findAllComponents
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.awt.Window
import java.util.concurrent.TimeUnit
import javax.swing.JDialog
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.concurrent.thread
import kotlin.test.assertNotNull

/** The real dialog of a failed GUI start (Issue #1963), on a display. */
@DisplayName("The dialog of a failed GUI start (#1963)")
class GuiStartFailureDialogIntegrationTest : AbstractFrameTestBase() {
	private fun openDialog(): JDialog? =
		Window.getWindows().filterIsInstance<JDialog>().firstOrNull { it.isShowing && it.title == TITLE }

	private fun textOf(dialog: JDialog): JTextArea = findAllComponents(dialog, JTextArea::class.java).single()

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	fun `it shows the text and holds the caller until the user closes it`() {
		val caller = thread { showGuiStartFailureDialog(TITLE, TEXT) }
		var dialog: JDialog? = null
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
		while (dialog == null) {
			check(System.nanoTime() < deadline) { "The dialog did not open" }
			Thread.sleep(POLL_MILLIS)
			SwingUtilities.invokeAndWait { dialog = openDialog() }
		}

		assertThat(caller.isAlive, name = "the caller waits").isEqualTo(true)
		SwingUtilities.invokeAndWait {
			val area = textOf(assertNotNull(dialog))
			assertThat(area.text).isEqualTo(TEXT)
			assertThat(area.isEditable).isFalse()
			dialog?.dispose()
		}
		caller.join()
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	fun `it opens on the event thread too, where a window fails to open`() {
		var shown: String? = null
		val closer =
			Timer(POLL_MILLIS.toInt()) {
				openDialog()?.let { dialog ->
					shown = textOf(dialog).text
					dialog.dispose()
				}
			}
		closer.start()
		try {
			SwingUtilities.invokeAndWait { showGuiStartFailureDialog(TITLE, TEXT) }
		} finally {
			closer.stop()
		}

		assertThat(shown).isEqualTo(TEXT)
	}

	private companion object {
		const val TITLE = "Cannot Open File"
		const val TEXT = "Cannot open file \"a.xml\": The file does not exist."
		const val POLL_MILLIS = 50L
	}
}
