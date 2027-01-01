/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Typed input of the step-time delta (Issue #1990)
*/

package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.testutil.findAllComponents
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.awt.event.ActionEvent
import java.awt.event.FocusEvent
import java.awt.event.KeyEvent
import java.util.Locale
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JSpinner
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

@DisplayName("SimulationControlPanel: typed step-time delta (#1990)")
class SimulationControlPanelDeltaInputTest {
	private val defaultLocale = Locale.getDefault()
	private val defaultSwingLocale = JComponent.getDefaultLocale()

	@AfterEach
	fun restoreLocale() {
		Locale.setDefault(defaultLocale)
		JComponent.setDefaultLocale(defaultSwingLocale)
	}

	/** Builds a panel under [locale] (the number format is fixed when the panel is built) and runs [check] on the EDT. */
	private fun withPanel(
		locale: Locale,
		check: (DeltaInput) -> Unit
	) {
		Locale.setDefault(locale)
		JComponent.setDefaultLocale(locale)
		SwingUtilities.invokeAndWait {
			val row = SimulationControlPanel().stepControls
			val spinner = findAllComponents(row, JSpinner::class.java).single()
			val hint = { findAllComponents(row, JLabel::class.java).single { it.name == "stepTimeDeltaRange" } }
			check(DeltaInput(spinner, hint))
		}
	}

	private class DeltaInput(
		val spinner: JSpinner,
		private val hintLabel: () -> JLabel
	) {
		val field = (spinner.editor as JSpinner.DefaultEditor).textField
		val hint: JLabel get() = hintLabel()

		/** Types [text] and presses Enter. */
		fun enter(text: String) {
			field.text = text
			val key = field.inputMap.get(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0))
			field.actionMap.get(key).actionPerformed(ActionEvent(field, ActionEvent.ACTION_PERFORMED, "enter"))
		}

		/** Types [text] and leaves the field. */
		fun leave(text: String) {
			field.text = text
			field.focusListeners.forEach { it.focusLost(FocusEvent(field, FocusEvent.FOCUS_LOST)) }
		}
	}

	@Test
	fun `a value out of range is refused, the old value restored and the range shown`() =
		withPanel(Locale.US) { input ->
			input.enter("343")

			assertThat(input.spinner.value).isEqualTo(1.0)
			assertThat(input.field.text).isEqualTo("1")
			assertThat(input.hint.isVisible).isTrue()
			assertThat(input.hint.text).isEqualTo("Delta: 0.001 to 60 s")
		}

	@Test
	fun `with a decimal comma, a decimal point is refused, not cut off`() =
		withPanel(Locale.forLanguageTag("cs-CZ")) { input ->
			input.enter("2.5")

			assertThat(input.spinner.value).isEqualTo(1.0)
			assertThat(input.field.text).isEqualTo("1")
			assertThat(input.hint.isVisible).isTrue()
			assertThat(input.hint.text).isEqualTo("Delta: 0,001 to 60 s")

			input.enter("2,5")

			assertThat(input.spinner.value).isEqualTo(2.5)
			assertThat(input.hint.isVisible).isFalse()
		}

	@Test
	fun `with a decimal point, a decimal comma is refused, not read as grouping`() =
		withPanel(Locale.US) { input ->
			input.leave("2,5")

			assertThat(input.spinner.value).isEqualTo(1.0)
			assertThat(input.field.text).isEqualTo("1")
			assertThat(input.hint.isVisible).isTrue()

			input.leave("2.5")

			assertThat(input.spinner.value).isEqualTo(2.5)
			assertThat(input.hint.isVisible).isFalse()
		}
}
