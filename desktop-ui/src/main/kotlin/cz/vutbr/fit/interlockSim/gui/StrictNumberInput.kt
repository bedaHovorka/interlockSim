/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyEvent
import java.text.DecimalFormat
import java.text.ParseException
import java.text.ParsePosition
import javax.swing.AbstractAction
import javax.swing.JFormattedTextField
import javax.swing.JLabel
import javax.swing.JSpinner
import javax.swing.KeyStroke
import javax.swing.text.DefaultFormatterFactory
import javax.swing.text.InternationalFormatter

private const val COMMIT_KEY = "interlocksim.commitNumber"

/**
 * A formatter that takes a text only when the whole of it is a number from [min] to [max]. The stock formatter reads
 * the start of a text and drops the rest, so "2.5" under a decimal comma became 2.
 */
private class WholeNumberTextFormatter(
	private val numberFormat: DecimalFormat,
	private val min: Double,
	private val max: Double
) : InternationalFormatter(numberFormat) {
	override fun stringToValue(text: String?): Any {
		val typed = text.orEmpty().trim()
		val position = ParsePosition(0)
		val value = numberFormat.parse(typed, position)?.toDouble()
		if (value == null || position.index != typed.length || value !in min..max) {
			throw ParseException(typed, position.index)
		}
		return value
	}
}

/**
 * Makes the text field of [spinner] refuse an input that is not wholly a number from [min] to [max] (Issue #1990): on
 * Enter and on leaving the field the old value comes back and the returned label, hidden otherwise, names the range.
 */
internal fun refuseUnreadableInput(
	spinner: JSpinner,
	min: Double,
	max: Double
): JLabel {
	val editor = spinner.editor as JSpinner.NumberEditor
	// Without this a decimal comma reads as a grouping mark where the decimal mark is a point: "2,5" became 25.
	val format = editor.format.apply { isGroupingUsed = false }
	val field = editor.textField
	field.formatterFactory = DefaultFormatterFactory(WholeNumberTextFormatter(format, min, max))
	field.value = spinner.value
	val hint = JLabel("Delta: ${format.format(min)} to ${format.format(max)} s")
	hint.isVisible = false
	spinner.addChangeListener { hint.isVisible = false }

	fun commit() {
		if (field.isEditValid) {
			field.commitEdit()
			hint.isVisible = false
		} else {
			field.value = spinner.value
			hint.isVisible = true
		}
	}
	field.focusLostBehavior = JFormattedTextField.PERSIST
	field.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), COMMIT_KEY)
	field.actionMap.put(
		COMMIT_KEY,
		object : AbstractAction() {
			override fun actionPerformed(e: ActionEvent) = commit()
		}
	)
	field.addFocusListener(
		object : FocusAdapter() {
			override fun focusLost(e: FocusEvent) = commit()
		}
	)
	return hint
}
