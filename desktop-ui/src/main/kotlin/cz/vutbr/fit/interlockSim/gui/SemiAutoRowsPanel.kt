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

import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.command.SemiAutoRowState
import cz.vutbr.fit.interlockSim.command.SemiAutoRowView
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * The SEMI_AUTO rows of the dispatcher dock (Issue #1619; ADR part 1 §4): each waiting row with Approve and Reject,
 * never a modal dialog. A row shows the command in words, its age as "n/2 steps" and the steps left before it goes
 * stale. A stale, refused or rejected row stays, greyed, with its outcome, until the operator clears it. A new row
 * never takes the keyboard focus; Approve, Reject and Clear are ordinary focusable buttons, so they are reachable by
 * keyboard (Goal 20). The header carries the hint [PAUSE_HINT]: at 1x the window is 2-4 s, so the procedure at
 * every speed is pause, judge, approve, resume.
 *
 * The holder is read on the EDT only ([render]); its listener hands over with `invokeLater`, never `invokeAndWait`,
 * so the simulation thread never waits for the GUI. Each row that goes stale is reported once to [onStaleRow] (the
 * Warnings entry).
 *
 * @since Issue #1619 (Goal 9B SP6.5)
 */
class SemiAutoRowsPanel : JPanel() {
	/** The header: the pause hint. */
	val header = JLabel(PAUSE_HINT)

	private val rowsBox = JPanel()
	private var holder: SemiAutoRowHolder? = null
	private val listener: () -> Unit = { SwingUtilities.invokeLater { render() } }
	private val warnedStale = mutableSetOf<Long>()
	private val shownRows = LinkedHashMap<Long, RowPanel>()

	/** Called on the EDT once for each row that went stale (approved or not): the Warnings entry. */
	var onStaleRow: ((SemiAutoRowView) -> Unit)? = null

	init {
		layout = BoxLayout(this, BoxLayout.PAGE_AXIS)
		isOpaque = false
		// Aligned like the dock's other rows; inside, every part starts at the left edge, so a mixed alignment
		// never offsets the rows and makes them narrower than the dock.
		alignmentX = Component.CENTER_ALIGNMENT
		rowsBox.layout = BoxLayout(rowsBox, BoxLayout.PAGE_AXIS)
		rowsBox.isOpaque = false
		rowsBox.alignmentX = Component.LEFT_ALIGNMENT
		val headerRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 2))
		headerRow.isOpaque = false
		headerRow.alignmentX = Component.LEFT_ALIGNMENT
		headerRow.add(header)
		add(headerRow)
		add(rowsBox)
		isVisible = false
	}

	/** Shows the rows of [rows] (EDT); `null` detaches the previous holder, as at a Stop. */
	fun bind(rows: SemiAutoRowHolder?) {
		holder?.removeListener(listener)
		holder = rows
		warnedStale.clear()
		shownRows.clear()
		rowsBox.removeAll()
		rowsBox.revalidate()
		rows?.addListener(listener)
		isVisible = rows != null
		render()
	}

	/**
	 * Brings the rows up to the holder; EDT only. A row already shown is updated in place (its text, buttons and
	 * greying), so a button the operator is on keeps the keyboard focus; only a new or a cleared row changes the
	 * panel's layout.
	 */
	fun render() {
		val views = holder?.views().orEmpty()
		val shown = views.mapTo(HashSet()) { it.id }
		val cleared = shownRows.values.filter { it.rowId !in shown }
		cleared.forEach { rowsBox.remove(it) }
		shownRows.keys.retainAll(shown)
		var changed = cleared.isNotEmpty()
		for (view in views) {
			val row = shownRows[view.id]
			if (row == null) {
				shownRows[view.id] = rowOf(view).also { rowsBox.add(it) }
				changed = true
			} else {
				row.show(view)
			}
		}
		views
			.filter { it.state == SemiAutoRowState.STALE && warnedStale.add(it.id) }
			.forEach { onStaleRow?.invoke(it) }
		if (changed) {
			rowsBox.revalidate()
			rowsBox.repaint()
		}
	}

	/** The buttons and labels of row [id], for tests and keyboard checks. */
	internal fun rowComponents(id: Long): RowComponents? = shownRows[id]?.components

	private fun rowOf(view: SemiAutoRowView): RowPanel {
		val approve = JButton("Approve")
		val reject = JButton("Reject")
		val clear = JButton("Clear")
		approve.addActionListener { holder?.approve(view.id) }
		reject.addActionListener { holder?.reject(view.id) }
		clear.addActionListener { holder?.clear(view.id) }
		return RowPanel(view.id, RowComponents(JLabel(), approve, reject, clear)).also { it.show(view) }
	}

	/** The components of one row. */
	internal data class RowComponents(
		val text: JLabel,
		val approve: JButton,
		val reject: JButton,
		val clear: JButton
	)

	/**
	 * One row: the text on top, wrapped at [ROW_TEXT_WIDTH], and the buttons on their own line below it. A single
	 * flow line reported a one-line height in the narrow dock, so the wrapped buttons were cut off (Issue #1619).
	 */
	private class RowPanel(
		val rowId: Long,
		val components: RowComponents
	) : JPanel(BorderLayout(0, 2)) {
		init {
			isOpaque = false
			alignmentX = Component.LEFT_ALIGNMENT
			val buttons = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0))
			buttons.isOpaque = false
			buttons.add(components.approve)
			buttons.add(components.reject)
			buttons.add(components.clear)
			add(components.text, BorderLayout.NORTH)
			add(buttons, BorderLayout.SOUTH)
		}

		/** Shows [view]: the text, the buttons its state offers and the greying of a settled row. */
		fun show(view: SemiAutoRowView) {
			val plain = rowText(view)
			if (components.text.toolTipText != plain) {
				components.text.text = htmlWrapped(plain, ROW_TEXT_WIDTH)
				components.text.toolTipText = plain
			}
			val waiting = view.state == SemiAutoRowState.WAITING
			components.approve.isVisible = waiting
			components.reject.isVisible = waiting
			components.clear.isVisible = view.settled
			components.text.isEnabled = !view.settled
		}

		/** The row takes the dock's width but never more than its own height in the rows' box. */
		override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
	}

	companion object {
		/** The row header's hint (Issue #1619). */
		const val PAUSE_HINT = "Pause to judge a row"

		/**
		 * The width a row's text wraps at, in points: the dock width ([SideDock.DOCK_WIDTH]) minus its borders, the
		 * row insets and a vertical scrollbar.
		 */
		const val ROW_TEXT_WIDTH: Int = SideDock.DOCK_WIDTH - 40

		/** One row in words: the command, its age in control steps and the steps left, or its outcome. */
		fun rowText(view: SemiAutoRowView): String =
			view.outcome?.let { "${view.summary}: $it" }
				?: "${view.summary} (${view.ageSteps}/${view.ageSteps + view.stepsLeft} steps, " +
				"${view.stepsLeft} left)"
	}
}
