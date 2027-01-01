/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	The text area of the dialogs with several lines (Issue #1990)
*/

package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import javax.swing.JTextArea
import javax.swing.SwingUtilities

@DisplayName("multiLineText: the body of a dialog with several lines")
class MultiLineTextTest {
	@Test
	fun `the text is read-only, wraps at words, starts at the top and scrolls`() =
		SwingUtilities.invokeAndWait {
			val pane = multiLineText("first\nsecond", rows = 8)
			val area = pane.viewport.view as JTextArea

			assertThat(area.text).isEqualTo("first\nsecond")
			assertThat(area.rows).isEqualTo(8)
			assertThat(area.columns).isEqualTo(60)
			assertThat(area.isEditable).isFalse()
			assertThat(area.lineWrap).isTrue()
			assertThat(area.wrapStyleWord).isTrue()
			assertThat(area.caretPosition).isEqualTo(0)
		}
}
