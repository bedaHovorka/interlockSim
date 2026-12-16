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
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.command.SemiAutoRowState
import cz.vutbr.fit.interlockSim.command.SemiAutoRowView
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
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

	private fun hold(train: String) =
		holder.hold(
			LowLevelBatch(1L, N, N, listOf(LowLevelCommand.AdmitTrain(train, ActionAuthor.LLM, 0L))),
			"admit train $train"
		)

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
		assertThat(c.text.text).isEqualTo("admit train T1 (1/2 steps, 1 left)")
		assertThat(c.approve.isVisible && c.reject.isVisible).isTrue()
		assertThat(c.approve.isFocusable && c.reject.isFocusable, name = "keyboard reachable").isTrue()
	}

	@Test
	fun `the header shows the pause hint`() {
		val panel = onEdt { SemiAutoRowsPanel() }

		assertThat(panel.header.text).isEqualTo("Pause to judge a row")
	}

	@Test
	fun `a new row does not take the keyboard focus`() {
		val panel = onEdt { SemiAutoRowsPanel().also { it.bind(holder) } }
		hold("T1")
		onEdt { panel.render() }

		assertThat(onEdt { KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner }).isNull()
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
		assertThat(c.text.text).isEqualTo("admit train T1: stale: replanned")
		assertThat(c.text.isEnabled, name = "greyed").isFalse()
		assertThat(c.approve.isVisible).isFalse()
		assertThat(c.clear.isVisible).isTrue()
		assertThat(warned.map { it.id }, name = "one Warnings entry").containsExactly(row.id)

		onEdt { c.clear.doClick() }
		assertThat(holder.views().isEmpty()).isTrue()
	}

	private companion object {
		const val N = 10L
	}
}
