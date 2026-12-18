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
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.context.navigation.ExpiryActObservers
import cz.vutbr.fit.interlockSim.context.navigation.ExpiryActRow
import cz.vutbr.fit.interlockSim.dispatcher.OrphanReservationSweeper
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.publish
import cz.vutbr.fit.interlockSim.sim.collision.CollisionWarning
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createMockShuntingContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.koin.core.module.Module
import javax.swing.SwingUtilities

/**
 * What the operator sees of a run's end and its counted acts (Issue #1622): the dashboard's run-health lines at run
 * end only, one Warnings entry per act as it happens, the R9 and summary entries once the snapshot is final (also
 * when a manual stop's deferred write delivers it later), and the observers installed on the run's context before
 * it runs. Headless (not on `AbstractFrameTestBase`).
 */
class RunEndDisplayTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private val notices = mutableListOf<CollisionWarning.RunNotice>()
	private lateinit var dashboard: MetricsDashboardPanel
	private lateinit var display: RunEndDisplay

	private fun onEdt(action: () -> Unit) = SwingUtilities.invokeAndWait(action)

	private fun setUpDisplay() {
		onEdt {
			dashboard = MetricsDashboardPanel()
			// Acts are handed over directly here; production posts them with invokeLater.
			display = RunEndDisplay(dashboard, showNotice = { notices += it }, toEdt = { it() })
		}
	}

	private fun text(name: String): String {
		var shown = ""
		onEdt { shown = dashboard.textOf(name) }
		return shown
	}

	@Test
	fun `an act on the simulation thread becomes one WARNING entry`() {
		setUpDisplay()

		display.expiryObserver.onAct("Train #1", ExpiryActRow.OCCUPYING_TAIL, 42.0)
		display.sweepObserver.onAct("Train #2", CountedAutomatic.SWEEP_PARTIAL, 43.0)

		assertThat(notices.map { it.text }).containsExactly(
			"Expiry (stalled tail) by EXPIRY: train Train #1",
			"Sweep (partial) by ORPHAN_SWEEP: train Train #2"
		)
		assertThat(notices.map { it.severity }.toSet()).isEqualTo(setOf(CollisionWarning.Severity.WARNING))
	}

	@Test
	fun `no failure line while the run goes, the end cause and the snapshot fill the lines at run end`() {
		setUpDisplay()
		val snapshot =
			RunHealthTextTest.llmSnapshot(
				RunEndCause.ENGINE_STALLED,
				mapOf(CountedAutomatic.EXPIRY_WHOLE_HOLDING to 1L, CountedAutomatic.SWEEP_STALE to 2L)
			)

		assertThat(text(MetricsDashboardPanel.FAILURE_NAME)).isEqualTo("")
		assertThat(text(MetricsDashboardPanel.RUN_NAME)).isEqualTo("Run: –")
		onEdt { display.runEnded(RunEndCause.ENGINE_STALLED, snapshot, runEndTime = 100.0, final = true) }

		assertThat(text(MetricsDashboardPanel.RUN_NAME)).isEqualTo("Run not clean: 1 expiries, 2 sweeps")
		assertThat(text(MetricsDashboardPanel.FAILURE_NAME)).isEqualTo("Failed: engine stalled (watchdog)")
		assertThat(text(MetricsDashboardPanel.P95_DN_NAME)).isEqualTo("p95 D−N: –")
	}

	@Test
	fun `a deferred snapshot after a manual stop updates the lines and lists the summaries once`() {
		setUpDisplay()
		repeat(21) { display.sweepObserver.onAct("T$it", CountedAutomatic.SWEEP_PHANTOM, it.toDouble()) }
		val listed = notices.size

		onEdt { display.runEnded(RunEndCause.MANUAL_STOP, null, runEndTime = 50.0, final = false) }
		assertThat(text(MetricsDashboardPanel.RUN_NAME)).isEqualTo("Run: –")
		assertThat(notices.size, name = "no summary before the final snapshot").isEqualTo(listed)

		val late = RunHealthTextTest.llmSnapshot(RunEndCause.MANUAL_STOP, mapOf(CountedAutomatic.SWEEP_PHANTOM to 21L))
		onEdt { display.runEnded(RunEndCause.MANUAL_STOP, late, runEndTime = 50.0, final = true) }

		assertThat(text(MetricsDashboardPanel.RUN_NAME)).isEqualTo("Run not clean: 0 expiries, 21 sweeps")
		assertThat(text(MetricsDashboardPanel.FAILURE_NAME)).isEqualTo("")
		assertThat(notices.drop(listed).map { it.text }).containsExactly("Sweep (phantom): 21 acts, 20 listed")
	}

	@Test
	fun `the run line counts at least the acts the Warnings tab saw`() {
		setUpDisplay()
		repeat(3) { display.expiryObserver.onAct("T$it", ExpiryActRow.OCCUPYING_TAIL, it.toDouble()) }
		// A timed-out run-end hand-off: the frozen snapshot counts no expiry.
		val frozen = RunHealthTextTest.llmSnapshot(RunEndCause.MANUAL_STOP)

		onEdt { display.runEnded(RunEndCause.MANUAL_STOP, frozen, runEndTime = 5.0, final = true) }

		assertThat(text(MetricsDashboardPanel.RUN_NAME)).isEqualTo("Run not clean: 3 expiries, 0 sweeps")
	}

	@Test
	fun `a new run clears the previous run's lines and counts`() {
		setUpDisplay()
		repeat(20) { display.expiryObserver.onAct("T", ExpiryActRow.WHOLE_HOLDING, 1.0) }
		onEdt { display.runEnded(RunEndCause.DISPATCHER_IDLE, null, runEndTime = 9.0, final = true) }
		val context = createMockShuntingContext()

		onEdt { display.runStarting(context) }
		notices.clear()
		display.expiryObserver.onAct("T", ExpiryActRow.WHOLE_HOLDING, 1.0)

		assertThat(text(MetricsDashboardPanel.FAILURE_NAME)).isEqualTo("")
		assertThat(notices.size, name = "the count restarted").isEqualTo(1)
	}

	@Test
	fun `the observers are installed on the run's context before it runs`() {
		setUpDisplay()
		val context = createMockShuntingContext()
		val sweeper = OrphanReservationSweeper(mockk(), mockk(), mockk())
		context.scope.publish(sweeper)

		onEdt { display.runStarting(context) }
		// A second start of the same context installs the same observers again, without failing.
		onEdt { display.runStarting(context) }

		assertThat(context.scope.get<ExpiryActObservers>().observer).isSameInstanceAs(display.expiryObserver)
		assertThat(sweeper.actObservers.observer).isSameInstanceAs(display.sweepObserver)
		assertThat(notices).isEmpty()
	}
}
