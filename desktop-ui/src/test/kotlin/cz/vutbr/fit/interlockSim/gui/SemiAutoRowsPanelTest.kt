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

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.command.SemiAutoRowState
import cz.vutbr.fit.interlockSim.command.SemiAutoRowView
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.awt.Container
import java.awt.KeyboardFocusManager
import javax.swing.SwingUtilities

/**
 * The SEMI_AUTO rows of the dispatcher dock, headless (Issue #1619; not on `AbstractFrameTestBase`, so CI runs it): a
 * row shows the command, its age and its buttons; a new row does not take the focus; a stale row shows its outcome
 * and adds one Warnings entry; the header shows the pause hint.
 */
@DisplayName("The SEMI_AUTO rows panel shows each row non-modally (Issue #1619)")
class SemiAutoRowsPanelTest {
	private val holder = SemiAutoRowHolder()

	private fun hold(train: String) = hold(train, "admit train $train")

	private fun hold(
		train: String,
		summary: String
	) = holder.hold(
		LowLevelBatch(1L, N, N, listOf(LowLevelCommand.AdmitTrain(train, ActionAuthor.LLM, 0L))),
		summary
	)

	/** Lays [container] out at [width] and its preferred height, then every nested container (no peer needed). */
	private fun layOut(
		container: Container,
		width: Int
	) {
		container.setSize(width, container.preferredSize.height)
		layOutNested(container)
	}

	private fun layOutNested(container: Container) {
		container.doLayout()
		container.components.filterIsInstance<Container>().forEach(::layOutNested)
	}

	private fun <T> onEdt(block: () -> T): T {
		var result: Result<T>? = null
		SwingUtilities.invokeAndWait { result = runCatching(block) }
		return checkNotNull(result).getOrThrow()
	}

	@Test
	fun `a row shows the command, its age and Approve and Reject, reachable by keyboard`() {
		val row = hold("T1")
		holder.takeDue(N + 1)
		val panel = onEdt { SemiAutoRowsPanel().also { it.bind(holder) } }

		val components = onEdt { panel.rowComponents(row.id) }
		assertThat(components).isNotNull()
		val c = checkNotNull(components)
		assertThat(c.text.toolTipText).isEqualTo("admit train T1 (1/2 steps, 1 left)")
		assertThat(c.approve.isVisible && c.reject.isVisible).isTrue()
		assertThat(c.approve.isFocusable && c.reject.isFocusable, name = "keyboard reachable").isTrue()
	}

	@Test
	fun `the header shows the pause hint`() {
		val panel = onEdt { SemiAutoRowsPanel() }

		assertThat(panel.header.text).isEqualTo("Pause to judge a row")
	}

	@Test
	fun `a drain and a new row keep the existing row's components, so its focus is never lost`() {
		val first = hold("T1")
		val panel = onEdt { SemiAutoRowsPanel().also { it.bind(holder) } }
		val before = checkNotNull(onEdt { panel.rowComponents(first.id) })

		holder.takeDue(N + 1)
		val second = hold("T2")
		onEdt { panel.render() }

		val after = checkNotNull(onEdt { panel.rowComponents(first.id) })
		assertThat(after.approve, name = "the same Approve button").isSameInstanceAs(before.approve)
		assertThat(after.text, name = "the same label").isSameInstanceAs(before.text)
		assertThat(after.text.toolTipText, name = "updated in place").isEqualTo("admit train T1 (1/2 steps, 1 left)")
		assertThat(onEdt { panel.rowComponents(second.id) }, name = "the new row is added").isNotNull()
		assertThat(onEdt { KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner }).isNull()
	}

	@Test
	fun `a cleared row leaves the panel and the others stay`() {
		val first = hold("T1")
		val second = hold("T2")
		val panel = onEdt { SemiAutoRowsPanel().also { it.bind(holder) } }
		val kept = checkNotNull(onEdt { panel.rowComponents(second.id) })
		holder.reject(first.id)
		holder.takeDue(N + 1)
		holder.clear(first.id)

		onEdt { panel.render() }

		assertThat(onEdt { panel.rowComponents(first.id) }).isNull()
		assertThat(checkNotNull(onEdt { panel.rowComponents(second.id) }).approve).isSameInstanceAs(kept.approve)
	}

	@Test
	fun `Approve and Reject mark the row in the holder`() {
		val first = hold("T1")
		val second = hold("T2")
		val panel = onEdt { SemiAutoRowsPanel().also { it.bind(holder) } }

		onEdt { checkNotNull(panel.rowComponents(first.id)).approve.doClick() }
		onEdt { checkNotNull(panel.rowComponents(second.id)).reject.doClick() }

		assertThat(holder.views().map { it.state })
			.containsExactly(SemiAutoRowState.APPROVED, SemiAutoRowState.REJECTED)
	}

	@Test
	fun `a stale row stays greyed with its outcome and adds one Warnings entry`() {
		val row = hold("T1")
		val warned = mutableListOf<SemiAutoRowView>()
		val panel = onEdt { SemiAutoRowsPanel().also { it.onStaleRow = { v -> warned += v } }.also { it.bind(holder) } }
		holder.takeDue(N + 3)
		holder.settle(row.id, SemiAutoRowState.STALE, SemiAutoRowHolder.OUTCOME_STALE)
		onEdt { panel.render() }
		onEdt { panel.render() }

		val c = checkNotNull(onEdt { panel.rowComponents(row.id) })
		assertThat(c.text.toolTipText).isEqualTo("admit train T1: stale: replanned")
		assertThat(c.text.isEnabled, name = "greyed").isFalse()
		assertThat(c.approve.isVisible).isFalse()
		assertThat(c.clear.isVisible).isTrue()
		assertThat(warned.map { it.id }, name = "one Warnings entry").containsExactly(row.id)

		onEdt { c.clear.doClick() }
		assertThat(holder.views().isEmpty()).isTrue()
	}

	@Test
	fun `a long row wraps its text and shows its buttons whole within the dock width`() {
		val summary = "route for Train #3 from zB to doA1"
		val rows = listOf("T1", "T2", "T3").map { hold(it, summary) }
		val panel = onEdt { SemiAutoRowsPanel().also { it.bind(holder) } }
		val width = SideDock.DOCK_WIDTH - 40

		onEdt { layOut(panel, width) }

		rows.forEach { row ->
			val c = checkNotNull(onEdt { panel.rowComponents(row.id) })
			val rowPanel = checkNotNull(c.text.parent)
			assertThat(rowPanel.width, name = "width of row ${row.id}").isEqualTo(width)
			assertThat(c.text.x + c.text.width, name = "text right edge of row ${row.id}")
				.isLessThanOrEqualTo(rowPanel.width)
			assertThat(c.text.preferredSize.width, name = "wrapped text width of row ${row.id}")
				.isLessThanOrEqualTo(rowPanel.width)
			assertThat(c.text.toolTipText).isEqualTo("$summary (0/2 steps, 2 left)")
			listOf(c.approve, c.reject).forEach { button ->
				val bounds = SwingUtilities.convertRectangle(button.parent, button.bounds, rowPanel)
				assertThat(button.height, name = "${button.text} height of row ${row.id}")
					.isEqualTo(button.preferredSize.height)
				assertThat(bounds.y + bounds.height, name = "${button.text} bottom of row ${row.id}")
					.isLessThanOrEqualTo(rowPanel.height)
				assertThat(bounds.x + bounds.width, name = "${button.text} right edge of row ${row.id}")
					.isLessThanOrEqualTo(rowPanel.width)
			}
		}
	}

	@Test
	fun `a row name with markup is escaped in the label and kept plain in the tooltip`() {
		val row = hold("T1", "admit train <b>T1</b> & co")
		val panel = onEdt { SemiAutoRowsPanel().also { it.bind(holder) } }

		val c = checkNotNull(onEdt { panel.rowComponents(row.id) })

		assertThat(c.text.text).contains("admit train &lt;b&gt;T1&lt;/b&gt; &amp; co")
		assertThat(c.text.toolTipText).isEqualTo("admit train <b>T1</b> & co (0/2 steps, 2 left)")
	}

	@Test
	fun `after the run end a waiting row offers Clear and no longer Approve or Reject`() {
		val row = hold("T1")
		val panel = onEdt { SemiAutoRowsPanel().also { it.bind(holder) } }

		holder.endRun()
		onEdt { panel.render() }

		val c = checkNotNull(onEdt { panel.rowComponents(row.id) })
		assertThat(c.approve.isVisible || c.reject.isVisible, name = "Approve or Reject").isFalse()
		assertThat(c.clear.isVisible).isTrue()
		assertThat(c.text.toolTipText).isEqualTo("admit train T1: run ended")
	}

	private companion object {
		const val N = 10L
	}
}
