/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Unit tests for MetricsDashboardPanel (Issue #675, Goal 6 SP3)
*/

package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.navigation.OpenContention
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.sim.metrics.MetricsSnapshot
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.sim.metrics.RunRecord
import cz.vutbr.fit.interlockSim.sim.metrics.RunStall
import cz.vutbr.fit.interlockSim.sim.metrics.toRunRecord
import cz.vutbr.fit.interlockSim.testutil.FakeMetricsCollectionService
import cz.vutbr.fit.interlockSim.testutil.flushEDT
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JScrollPane
import javax.swing.SwingUtilities

// The narrow-panel scroll check keeps its panel sizes named (PR #1430 review: no magic constants).
private const val NARROWER_THAN_A_FIGURE_WIDTH = 60
private const val PANEL_HEIGHT_GIVING_ONE_FIGURE_PER_LINE = 400

/**
 * How long one wait of a polling test may take (Issue #1928). It only guards against a hang and is no
 * expectation about speed: a wait returns as soon as its condition holds. The final poll alone needs a
 * timer, an EDT hop and a worker for each of its retries, so on a loaded machine it takes many times its
 * idle second or two.
 */
private const val AWAIT_BUDGET_SECONDS = 30L

/** The test timeout, above the sum of the waits of any one polling test. */
private const val POLLING_TEST_TIMEOUT_SECONDS = 120L

@DisplayName("MetricsDashboardPanel")
class MetricsDashboardPanelTest {
	private val snapshot =
		MetricsSnapshot(
			time = 123.45,
			conflictCount = 7,
			completedTrains = 12,
			throughput = 0.006,
			totalWaitSeconds = 30.0,
			averageWaitSeconds = 3.25,
			occupiedBlocks = 5,
			totalBlocks = 20,
			utilization = 0.25,
			queuedTrains = 1,
			blockedTrains = 2,
			openContentions = 3
		)

	/** The record of an ended run, built from a zero summary so no [FakeMetricsCollectionService] read is counted. */
	private fun record(
		classification: RunEndClassification,
		stall: RunStall? = null
	): RunRecord =
		checkNotNull(
			FakeMetricsCollectionService()
				.runEndSummary()
				.copy(classification = classification, endTime = 99.0, stall = stall)
				.toRunRecord()
		) { "ended summary" }

	private var panel: MetricsDashboardPanel? = null

	@AfterEach
	fun tearDown() {
		panel?.let { SwingUtilities.invokeAndWait { it.detach() } }
	}

	private fun onEdt(action: () -> Unit) = SwingUtilities.invokeAndWait(action)

	private fun newPanel(): MetricsDashboardPanel {
		var created: MetricsDashboardPanel? = null
		onEdt { created = MetricsDashboardPanel() }
		return created!!.also { panel = it }
	}

	/** Waits (EDT flushes) until [label] of [p] shows a text that contains [expected]. */
	private fun awaitText(
		p: MetricsDashboardPanel,
		label: String,
		expected: String
	) {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_BUDGET_SECONDS)
		var text = ""
		while (System.nanoTime() < deadline) {
			flushEDT()
			onEdt { text = p.textOf(label) }
			if (expected in text) return
			Thread.sleep(20)
		}
		assertThat(text).contains(expected)
	}

	/** Waits until [fake]'s run record was read at least [reads] times. */
	private fun awaitReads(
		fake: FakeMetricsCollectionService,
		reads: Int
	) {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_BUDGET_SECONDS)
		while (fake.runRecordReads.get() < reads && System.nanoTime() < deadline) Thread.sleep(5)
		assertThat(fake.runRecordReads.get()).isGreaterThanOrEqualTo(reads)
	}

	/** Waits until [p] has processed its last poll of the run and dropped the run. */
	private fun awaitRunClosed(p: MetricsDashboardPanel) {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_BUDGET_SECONDS)
		var open = true
		while (open && System.nanoTime() < deadline) {
			onEdt { open = p.hasOpenRun }
			if (open) Thread.sleep(20)
		}
		assertThat(open).isFalse()
	}

	@Nested
	@DisplayName("DashboardText formatting")
	inner class Formatting {
		@Test
		@DisplayName("formats the four KPIs and the capacity pressure of a snapshot")
		fun formatsSnapshot() {
			val text = DashboardText.of(DashboardReading(snapshot, emptyList()))

			assertThat(text.averageWait).isEqualTo("Avg wait: 3.3 s")
			assertThat(text.conflicts).isEqualTo("Conflicts: 7")
			assertThat(text.throughput).isEqualTo("Throughput: 21.6 trains/h (12 done)")
			assertThat(text.utilization).isEqualTo("Utilization: 25 % (5/20 blocks)")
			assertThat(text.queued).isEqualTo("Queued: 1")
			assertThat(text.blocked).isEqualTo("Blocked: 2")
			assertThat(text.openContentions).isEqualTo("Open contentions: 3")
			assertThat(text.time).isEqualTo("t = 123.5 s")
		}

		@Test
		@DisplayName("stall and end cause are dashes until the run ended")
		fun runEndFiguresAreDashesMidRun() {
			val text = DashboardText.of(DashboardReading(snapshot, emptyList()))

			assertThat(text.stall).isEqualTo(DashboardText.EMPTY.stall)
			assertThat(text.endCause).isEqualTo(DashboardText.EMPTY.endCause)
		}

		@Test
		@DisplayName("after the run it shows the end classification and the stalled trains")
		fun showsEndCauseAndStall() {
			val stalled = record(RunEndClassification.STALLED, RunStall(listOf("t1", "t2"), setOf("t2", "t1"), 3, 99.0))

			assertThat(DashboardText.of(DashboardReading(snapshot, emptyList(), stalled)).stall)
				.isEqualTo("Stall: yes (t1, t2)")
			assertThat(DashboardText.of(DashboardReading(snapshot, emptyList(), stalled)).endCause)
				.isEqualTo("End: STALLED")
			val natural = record(RunEndClassification.NATURAL_COMPLETION)
			val naturalText = DashboardText.of(DashboardReading(snapshot, emptyList(), natural))
			assertThat(naturalText.stall).isEqualTo("Stall: none")
			assertThat(naturalText.endCause).isEqualTo("End: NATURAL_COMPLETION")
		}

		@Test
		@DisplayName("with the train-wait group off the capacity pressure is absent, not zero")
		fun trainWaitOffShowsDashes() {
			val text = DashboardText.of(DashboardReading(snapshot, emptyList(), trainWaitEnabled = false))

			assertThat(text.queued).isEqualTo(DashboardText.EMPTY.queued)
			assertThat(text.blocked).isEqualTo(DashboardText.EMPTY.blocked)
			assertThat(text.openContentions).isEqualTo(DashboardText.EMPTY.openContentions)
			assertThat(text.contentionDetail).isNull()
			assertThat(text.conflicts).isEqualTo("Conflicts: 7")
		}

		@Test
		@DisplayName("open contentions are listed in the tooltip, an owner that left is said so")
		fun contentionDetail() {
			val lines = listOf(ContentionLine("t2", "t1", 10.0), ContentionLine("t3", null, 12.5))

			val detail = DashboardText.of(DashboardReading(snapshot, lines)).contentionDetail

			assertThat(detail!!).contains("t2 waits for t1 since 10.0 s")
			assertThat(detail).contains("t3 owner has left the block since 12.5 s")
			assertThat(DashboardText.of(DashboardReading(snapshot, emptyList())).contentionDetail).isNull()
		}
	}

	@Nested
	@DisplayName("polling")
	inner class Polling {
		@Test
		@Timeout(value = POLLING_TEST_TIMEOUT_SECONDS, unit = TimeUnit.SECONDS)
		@DisplayName("shows the published snapshot, read off the EDT")
		fun showsPublishedSnapshotOffEdt() {
			val fake = FakeMetricsCollectionService()
			fake.published = snapshot
			val p = newPanel()

			onEdt { p.start(fake) }
			awaitText(p, MetricsDashboardPanel.CONFLICTS_NAME, "Conflicts: 7")

			assertThat(p.textOf(MetricsDashboardPanel.AVERAGE_WAIT_NAME)).isEqualTo("Avg wait: 3.3 s")
			assertThat(fake.latestSnapshotThreads).isNotEmpty()
			assertThat(fake.latestSnapshotThreads.any { it.contains("AWT-EventQueue") }).isFalse()
		}

		@Test
		@Timeout(value = POLLING_TEST_TIMEOUT_SECONDS, unit = TimeUnit.SECONDS)
		@DisplayName("follows the service while it runs and lists the open contentions")
		fun followsService() {
			val fake = FakeMetricsCollectionService()
			fake.published = snapshot
			fake.contentions = listOf(OpenContention("t2", mockk<DynamicTrackBlock>(relaxed = true), "t1", 10.0))
			val p = newPanel()
			onEdt { p.start(fake) }
			awaitText(p, MetricsDashboardPanel.CONFLICTS_NAME, "Conflicts: 7")

			fake.published = snapshot.copy(conflictCount = 9, queuedTrains = 4)
			awaitText(p, MetricsDashboardPanel.CONFLICTS_NAME, "Conflicts: 9")

			assertThat(p.textOf(MetricsDashboardPanel.QUEUED_NAME)).isEqualTo("Queued: 4")
		}

		@Test
		@Timeout(value = POLLING_TEST_TIMEOUT_SECONDS, unit = TimeUnit.SECONDS)
		@DisplayName("a natural stop makes a last poll with the run record and ends the polling")
		fun naturalStopReadsRunEndAndStopsPolling() {
			val fake = FakeMetricsCollectionService()
			fake.published = snapshot
			val p = newPanel()
			onEdt { p.start(fake) }
			awaitText(p, MetricsDashboardPanel.CONFLICTS_NAME, "Conflicts: 7")
			fake.published = snapshot.copy(conflictCount = 11)
			fake.record = record(RunEndClassification.CUTOFF_WITH_UNFINISHED_JOURNEYS)

			onEdt { p.stop(manual = false) }
			awaitText(p, MetricsDashboardPanel.END_CAUSE_NAME, "CUTOFF_WITH_UNFINISHED_JOURNEYS")

			assertThat(p.textOf(MetricsDashboardPanel.CONFLICTS_NAME)).isEqualTo("Conflicts: 11")
			assertThat(p.isPolling).isFalse()
			assertThat(p.textOf(MetricsDashboardPanel.STALL_NAME)).isEqualTo("Stall: none")
			assertThat(fake.runEndSummaryReads.get()).isEqualTo(0)
			val reads = fake.latestSnapshotThreads.size
			Thread.sleep(700)
			flushEDT()
			assertThat(fake.latestSnapshotThreads.size).isEqualTo(reads)
		}

		@Test
		@Timeout(value = POLLING_TEST_TIMEOUT_SECONDS, unit = TimeUnit.SECONDS)
		@DisplayName("a natural stop without a record shows a dash for the end cause, never stopped manually")
		fun naturalStopWithoutRecordShowsDash() {
			val fake = FakeMetricsCollectionService()
			fake.published = snapshot
			val p = newPanel()
			onEdt { p.start(fake) }
			awaitText(p, MetricsDashboardPanel.CONFLICTS_NAME, "Conflicts: 7")
			val readsBefore = fake.runRecordReads.get()
			fake.published = snapshot.copy(conflictCount = 11)

			onEdt { p.stop(manual = false) }
			awaitReads(fake, readsBefore + 1 + MetricsDashboardPanel.RECORD_RETRIES)
			// Only the last retry's done() shows the end cause as it stays (#1942).
			awaitRunClosed(p)

			assertThat(p.textOf(MetricsDashboardPanel.CONFLICTS_NAME)).isEqualTo("Conflicts: 11")
			assertThat(p.textOf(MetricsDashboardPanel.END_CAUSE_NAME)).isEqualTo(DashboardText.EMPTY.endCause)
			assertThat(p.textOf(MetricsDashboardPanel.STALL_NAME)).isEqualTo(DashboardText.EMPTY.stall)
			assertThat(fake.runEndSummaryReads.get()).isEqualTo(0)
		}

		@Test
		@Timeout(value = POLLING_TEST_TIMEOUT_SECONDS, unit = TimeUnit.SECONDS)
		@DisplayName("a manual stop after RunEnded shows the record's end cause and stall")
		fun manualStopAfterRunEndedShowsRecord() {
			val fake = FakeMetricsCollectionService()
			fake.published = snapshot
			val p = newPanel()
			onEdt { p.start(fake) }
			awaitText(p, MetricsDashboardPanel.CONFLICTS_NAME, "Conflicts: 7")
			fake.record = record(RunEndClassification.STALLED, RunStall(listOf("t1", "t2"), setOf("t2", "t1"), 3, 99.0))

			onEdt { p.stop(manual = true) }
			awaitText(p, MetricsDashboardPanel.END_CAUSE_NAME, "STALLED")

			assertThat(p.textOf(MetricsDashboardPanel.END_CAUSE_NAME)).isEqualTo("End: STALLED")
			assertThat(p.textOf(MetricsDashboardPanel.STALL_NAME)).isEqualTo("Stall: yes (t1, t2)")
			assertThat(p.isPolling).isFalse()
			assertThat(fake.runEndSummaryReads.get()).isEqualTo(0)
		}

		@Test
		@Timeout(value = POLLING_TEST_TIMEOUT_SECONDS, unit = TimeUnit.SECONDS)
		@DisplayName("a record that arrives just after a manual stop is shown, not stopped manually")
		fun recordArrivingAfterManualStopIsShown() {
			val fake = FakeMetricsCollectionService()
			fake.published = snapshot
			val p = newPanel()
			onEdt { p.start(fake) }
			awaitText(p, MetricsDashboardPanel.CONFLICTS_NAME, "Conflicts: 7")
			val readsBefore = fake.runRecordReads.get()
			val gate = CountDownLatch(1)

			// The gate holds the first final poll after it read the record: the worker reads the record before
			// it parks on the gate, so the record is set here while that poll is still in flight and no retry
			// timer starts meanwhile (Issue #1928). The hold is bounded: the fake opens the gate itself after
			// FakeMetricsCollectionService.GATE_TIMEOUT_SECONDS = 10 s. An in-flight periodic poll can hold on
			// the gate instead; the final poll then starts only after the gate self-opens (10 s later), reads
			// no record and parks on it in turn.
			onEdt {
				fake.latestSnapshotGate = gate
				p.stop(manual = true)
			}
			awaitReads(fake, readsBefore + 1) // the final poll found no record yet
			fake.record = record(RunEndClassification.TERMINATED_EARLY)
			gate.countDown()

			awaitText(p, MetricsDashboardPanel.END_CAUSE_NAME, "TERMINATED_EARLY")
			assertThat(p.textOf(MetricsDashboardPanel.END_CAUSE_NAME)).isEqualTo("End: TERMINATED_EARLY")
			assertThat(p.textOf(MetricsDashboardPanel.STALL_NAME)).isEqualTo("Stall: none")
		}

		@Test
		@Timeout(value = POLLING_TEST_TIMEOUT_SECONDS, unit = TimeUnit.SECONDS)
		@DisplayName("a manual stop whose record never comes says stopped manually after the bounded retries")
		fun manualStopWithoutRecordAfterRetries() {
			val fake = FakeMetricsCollectionService()
			fake.published = snapshot
			val p = newPanel()
			onEdt { p.start(fake) }
			awaitText(p, MetricsDashboardPanel.CONFLICTS_NAME, "Conflicts: 7")
			val readsBefore = fake.runRecordReads.get()

			onEdt { p.stop(manual = true) }
			awaitText(p, MetricsDashboardPanel.END_CAUSE_NAME, "stopped manually")

			assertThat(p.textOf(MetricsDashboardPanel.END_CAUSE_NAME)).isEqualTo("End: stopped manually")
			assertThat(fake.runRecordReads.get() - readsBefore)
				.isEqualTo(1 + MetricsDashboardPanel.RECORD_RETRIES)
		}

		@Test
		@Timeout(value = POLLING_TEST_TIMEOUT_SECONDS, unit = TimeUnit.SECONDS)
		@DisplayName("detach stops the timer and clears the figures")
		fun detachClears() {
			val fake = FakeMetricsCollectionService()
			fake.published = snapshot
			val p = newPanel()
			onEdt { p.start(fake) }
			awaitText(p, MetricsDashboardPanel.CONFLICTS_NAME, "Conflicts: 7")
			assertThat(p.isPolling).isTrue()

			onEdt { p.detach() }

			assertThat(p.isPolling).isFalse()
			assertThat(p.textOf(MetricsDashboardPanel.CONFLICTS_NAME)).doesNotContain("7")
			assertThat(p.textOf(MetricsDashboardPanel.CONFLICTS_NAME)).isEqualTo(DashboardText.EMPTY.conflicts)
		}

		@Test
		@Timeout(value = POLLING_TEST_TIMEOUT_SECONDS, unit = TimeUnit.SECONDS)
		@DisplayName("a run started with the train-wait group off shows dashes for the capacity pressure")
		fun trainWaitOffRun() {
			val fake = FakeMetricsCollectionService()
			fake.published = snapshot
			val p = newPanel()

			onEdt { p.start(fake, trainWaitEnabled = false) }
			awaitText(p, MetricsDashboardPanel.CONFLICTS_NAME, "Conflicts: 7")

			assertThat(p.textOf(MetricsDashboardPanel.QUEUED_NAME)).isEqualTo(DashboardText.EMPTY.queued)
			assertThat(p.textOf(MetricsDashboardPanel.OPEN_CONTENTIONS_NAME)).isEqualTo(DashboardText.EMPTY.openContentions)
		}

		@Test
		@Timeout(value = POLLING_TEST_TIMEOUT_SECONDS, unit = TimeUnit.SECONDS)
		@DisplayName("an obsolete final poll of the same service does not freeze the restarted run")
		fun restartWithSameServiceIgnoresObsoleteFinalPoll() {
			val fake = FakeMetricsCollectionService()
			fake.published = snapshot
			val p = newPanel()
			onEdt { p.start(fake) }
			awaitText(p, MetricsDashboardPanel.CONFLICTS_NAME, "Conflicts: 7")
			val gate = CountDownLatch(1)
			fake.latestSnapshotGate = gate

			onEdt { p.stop(manual = false) } // the old final poll hangs on the gate
			onEdt { p.start(fake) } // restarted with the same service
			gate.countDown()
			fake.published = snapshot.copy(conflictCount = 9)

			awaitText(p, MetricsDashboardPanel.CONFLICTS_NAME, "Conflicts: 9")
			assertThat(p.isPolling).isTrue()
			fake.published = snapshot.copy(conflictCount = 10)
			awaitText(p, MetricsDashboardPanel.CONFLICTS_NAME, "Conflicts: 10")
		}

		@Test
		@Timeout(value = POLLING_TEST_TIMEOUT_SECONDS, unit = TimeUnit.SECONDS)
		@DisplayName("an obsolete poll of another service does not swallow the new run's final poll")
		fun restartWithOtherServiceKeepsFinalPoll() {
			val old = FakeMetricsCollectionService()
			old.published = snapshot
			val gate = CountDownLatch(1)
			old.latestSnapshotGate = gate
			val fresh = FakeMetricsCollectionService()
			fresh.published = snapshot.copy(conflictCount = 5)
			fresh.record = record(RunEndClassification.NATURAL_COMPLETION)
			val p = newPanel()
			onEdt { p.start(old) } // its poll hangs on the gate

			onEdt { p.start(fresh) }
			onEdt { p.stop(manual = false) }
			awaitText(p, MetricsDashboardPanel.END_CAUSE_NAME, "NATURAL_COMPLETION")
			gate.countDown()
			flushEDT()

			assertThat(p.textOf(MetricsDashboardPanel.CONFLICTS_NAME)).isEqualTo("Conflicts: 5")
			assertThat(fresh.runEndSummaryReads.get()).isEqualTo(0)
		}

		@Test
		@DisplayName("a panel narrower than a figure scrolls sideways instead of clipping it")
		fun narrowPanelScrolls() {
			val p = newPanel()
			var scrollable = false
			var rowsWider = false
			onEdt {
				// One figure per line (Issue #1421): only a panel narrower than a figure must scroll
				p.setSize(NARROWER_THAN_A_FIGURE_WIDTH, PANEL_HEIGHT_GIVING_ONE_FIGURE_PER_LINE)
				p.doLayout()
				val scroll = p.components.filterIsInstance<JScrollPane>().single()
				scroll.doLayout()
				scrollable = scroll.horizontalScrollBar.isVisible
				rowsWider = scroll.viewport.view.preferredSize.width > scroll.viewport.width
			}

			assertThat(rowsWider).isTrue()
			assertThat(scrollable).isTrue()
		}
	}
}
