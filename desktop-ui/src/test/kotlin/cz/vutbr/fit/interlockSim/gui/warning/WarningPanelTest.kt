/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Unit tests for WarningListModel and WarningPanel (Issue #616, Goal 3 SP6)
*/

package cz.vutbr.fit.interlockSim.gui.warning

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.gui.layoutNotice
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.sim.collision.CollisionWarning
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_SECONDS
import cz.vutbr.fit.interlockSim.testutil.flushEDT
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.SwingUtilities

/**
 * Tests for [WarningListModel] and [WarningPanel].
 *
 * Covers EDT-safe mutations, [WarningListModel.hasCriticalWarning] query,
 * and [WarningPanel.clearWarnings].
 */
@DisplayName("WarningListModel and WarningPanel")
class WarningPanelTest {
	private lateinit var model: WarningListModel
	private lateinit var panel: WarningPanel

	private val reservation =
		CollisionWarning.ReservationConflict(
			trainId = "Train-A",
			conflictingTrainId = "Train-B",
			time = 10.0
		)

	private val violation =
		CollisionWarning.BlockEntryViolation(
			trainId = "Train-A",
			block = mockk(relaxed = true),
			time = 15.0
		)

	private val advisory =
		CollisionWarning.ReservationConflict(
			trainId = "Train #19",
			conflictingTrainId = "Train #18",
			time = 601.0,
			severity = CollisionWarning.Severity.WARNING
		)

	@BeforeEach
	fun setUp() {
		model = WarningListModel()
		panel = WarningPanel()
	}

	// ── WarningListModel ──────────────────────────────────────────────────────

	@Test
	@DisplayName("model is empty by default")
	fun modelEmptyByDefault() {
		assertThat(model.isEmpty).isTrue()
		assertThat(model.hasCriticalWarning()).isFalse()
	}

	@Test
	@DisplayName("addWarning on EDT adds element to model")
	fun addWarningOnEdtAddsElement() {
		SwingUtilities.invokeAndWait { model.addWarning(reservation) }

		assertThat(model.size()).isEqualTo(1)
		assertThat(model.getElementAt(0)).isEqualTo(reservation)
		assertThat(model.hasCriticalWarning()).isTrue()
	}

	@Test
	@DisplayName("addWarning from background thread dispatches to EDT")
	fun addWarningFromBackgroundDispatchesToEdt() {
		val latch = CountDownLatch(1)

		Thread {
			model.addWarning(violation)
			// Wait until EDT processes the invokeLater
			SwingUtilities.invokeLater { latch.countDown() }
		}.start()

		assertThat(latch.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)).isTrue()
		flushEDT()

		assertThat(model.size()).isEqualTo(1)
		assertThat(model.hasCriticalWarning()).isTrue()
	}

	@Test
	@DisplayName("clearWarnings on EDT empties model")
	fun clearWarningsOnEdtEmptiesModel() {
		SwingUtilities.invokeAndWait {
			model.addWarning(reservation)
			model.clearWarnings()
		}

		assertThat(model.isEmpty).isTrue()
		assertThat(model.hasCriticalWarning()).isFalse()
	}

	@Test
	@DisplayName("multiple warnings are accumulated in insertion order")
	fun multipleWarningsAccumulated() {
		SwingUtilities.invokeAndWait {
			model.addWarning(reservation)
			model.addWarning(violation)
		}

		assertThat(model.size()).isEqualTo(2)
		assertThat(model.getElementAt(0)).isEqualTo(reservation)
		assertThat(model.getElementAt(1)).isEqualTo(violation)
	}

	// ── WarningPanel ─────────────────────────────────────────────────────────

	@Test
	@DisplayName("panel is initially empty")
	fun panelInitiallyEmpty() {
		assertThat(panel.listModel.isEmpty).isTrue()
		assertThat(panel.hasCriticalWarning()).isFalse()
	}

	@Test
	@DisplayName("addWarning on panel delegates to listModel")
	fun addWarningDelegatesToModel() {
		panel.addWarning(reservation)
		flushEDT()

		assertThat(panel.listModel.size()).isEqualTo(1)
		assertThat(panel.hasCriticalWarning()).isTrue()
	}

	@Test
	@DisplayName("clearWarnings on panel empties listModel")
	fun clearWarningsEmptiesModel() {
		panel.addWarning(reservation)
		flushEDT()

		SwingUtilities.invokeAndWait { panel.clearWarnings() }

		assertThat(panel.listModel.isEmpty).isTrue()
		assertThat(panel.hasCriticalWarning()).isFalse()
	}

	@Test
	@DisplayName("clearWarnings invokes the onClear callback")
	fun clearWarningsInvokesOnClearCallback() {
		var called = false
		panel.onClear = { called = true }

		panel.addWarning(reservation)
		flushEDT()
		SwingUtilities.invokeAndWait { panel.clearWarnings() }

		assertThat(called).isTrue()
	}

	@Test
	@DisplayName("clearWarnings does not throw when onClear is null")
	fun clearWarningsDoesNotThrowWhenOnClearIsNull() {
		panel.addWarning(reservation)
		flushEDT()

		SwingUtilities.invokeAndWait { panel.clearWarnings() }

		assertThat(panel.listModel.isEmpty).isTrue()
	}

	// ── Severity (Issue #1331) ────────────────────────────────────────────────

	@Test
	@DisplayName("an advisory WARNING alone is no critical warning")
	fun advisoryWarningIsNotCritical() {
		SwingUtilities.invokeAndWait { model.addWarning(advisory) }

		assertThat(model.size).isEqualTo(1)
		assertThat(model.hasCriticalWarning()).isFalse()

		SwingUtilities.invokeAndWait { model.addWarning(reservation) }
		assertThat(model.hasCriticalWarning()).isTrue()
	}

	@Test
	@DisplayName("the renderer draws an advisory in the list color and names it unresolved at run end")
	fun rendererShowsAdvisoryWithoutCriticalPresentation() {
		val list = JList<CollisionWarning>()
		val renderer = WarningPanel.WarningCellRenderer()

		val advisoryCell = renderer.getListCellRendererComponent(list, advisory, 0, false, false) as JLabel
		assertThat(advisoryCell.text).contains("Unresolved at run end")
		assertThat(advisoryCell.text.startsWith("⚠")).isFalse()
		assertThat(advisoryCell.foreground).isEqualTo(list.foreground)

		val criticalCell = renderer.getListCellRendererComponent(list, reservation, 1, false, false) as JLabel
		assertThat(criticalCell.text).contains("ReservationConflict")
		assertThat(criticalCell.foreground).isEqualTo(WarningPanel.CRITICAL_COLOR)
	}

	@Test
	@DisplayName("a layout notice is marked as a warning, not as an information (#1990)")
	fun rendererMarksLayoutNoticeAsWarning() {
		val list = JList<CollisionWarning>()
		val renderer = WarningPanel.WarningCellRenderer()

		val cell = renderer.getListCellRendererComponent(list, layoutNotice("Tracks cross."), 0, false, false) as JLabel

		// A font without the sign gets "!" instead, so the row never starts with a box.
		val mark = if (cell.font.canDisplay('⚠')) "⚠" else "!"
		assertThat(cell.text).isEqualTo("$mark Tracks cross.")
		assertThat(cell.foreground).isEqualTo(list.foreground)
	}

	@Test
	@DisplayName("a selected advisory uses the selection color and its tooltip names the block")
	fun rendererShowsSelectedAdvisoryWithBlockTooltip() {
		val list = JList<CollisionWarning>()
		val renderer = WarningPanel.WarningCellRenderer()
		val block = mockk<DynamicTrackBlock>(relaxed = true)
		every { block.name } returns "k4"

		val cell =
			renderer.getListCellRendererComponent(list, advisory.copy(conflictingBlock = block), 0, true, false) as JLabel

		assertThat(cell.foreground).isEqualTo(list.selectionForeground)
		assertThat(cell.toolTipText).contains("Unresolved at run end")
		assertThat(cell.toolTipText).contains("Block: k4")
	}

	// ── Warning count (Issue #1421) ───────────────────────────────────────────

	@Test
	@DisplayName("onCountChanged reports the count after each add and after clear")
	fun onCountChangedReportsCount() {
		val counts = mutableListOf<Int>()
		SwingUtilities.invokeAndWait {
			panel.onCountChanged = { counts.add(it) }
			panel.addWarning(reservation)
			panel.addWarning(advisory)
			assertThat(panel.warningCount).isEqualTo(2)
			panel.clearWarnings()
			assertThat(panel.warningCount).isEqualTo(0)
		}

		assertThat(counts.first()).isEqualTo(1)
		assertThat(counts[1]).isEqualTo(2)
		assertThat(counts.last()).isEqualTo(0)
	}
}
