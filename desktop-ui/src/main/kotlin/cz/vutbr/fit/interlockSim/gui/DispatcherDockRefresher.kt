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

import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherQueueGauge
import cz.vutbr.fit.interlockSim.dispatcher.ModelProfileHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.dispatcherRuntimeOrNull
import cz.vutbr.fit.interlockSim.dispatcher.planner.LastRefusalBoard
import cz.vutbr.fit.interlockSim.dispatcher.planner.LlmReachabilityBoard
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleBoard
import org.koin.core.scope.Scope
import javax.swing.Timer

/**
 * Refreshes the dispatcher-dock line of [panel] on a Swing timer (Issue #1624). At the start of a run ([start]) it
 * resolves, once, the run's published holders: the queue gauge of the context's dispatcher runtime, the
 * silent-cycle board and the reachability board of its cycle history, and the board of the last refusals (Issue
 * #1937). Each tick then reads their published immutable values, never a queue, never a queue lock and never live
 * simulation state. [stop] refreshes a last time and stops the timer.
 *
 * EDT only.
 *
 * @since Issue #1624 (Goal 9B SP10.8)
 */
internal class DispatcherDockRefresher(
	private val panel: DispatcherControlPanel,
	intervalMillis: Int = DEFAULT_INTERVAL_MILLIS,
	private val onUnreachable: (since: Double) -> Unit = {}
) {
	private val timer = Timer(intervalMillis) { refresh() }

	/** The reachability board of the bound run (Issue #1626), `null` for a run with no LLM. */
	private var reachabilityBoard: LlmReachabilityBoard? = null

	/** The outages of the bound run already listed in the Warnings tab (Issue #1626). */
	private var listedOutages = 0

	/**
	 * Binds the line to the run of [context] (`null`: no run values) and starts refreshing it. Since Issue #1626 it
	 * also binds the run's reachability board: each new outage calls [onUnreachable] once, with its T.
	 */
	fun start(context: SimulationContext?) {
		val history = context?.scope?.getOrNull<CycleHistory>()
		bind(
			context?.scope?.dispatcherRuntimeOrNull()?.queueGauge,
			history?.silentCycleBoard,
			history?.reachabilityBoard?.takeIf { context.scope.isLlmRun() },
			context?.scope?.getOrNull<LastRefusalBoard>()
		)
	}

	/**
	 * Binds the line to a run's [gauge], [board], [reachability] board and [refusals] (each `null`: no such values) and
	 * starts refreshing it.
	 */
	internal fun bind(
		gauge: DispatcherQueueGauge?,
		board: SilentCycleBoard?,
		reachability: LlmReachabilityBoard? = null,
		refusals: LastRefusalBoard? = null
	) {
		reachabilityBoard = reachability
		listedOutages = 0
		panel.dockSource = {
			DispatcherDockValues(gauge?.latest, board?.latest, reachability?.latest, refusals?.waitingTrains())
		}
		refresh()
		timer.restart()
	}

	/**
	 * Stops refreshing; the line keeps the run's last values. The source is frozen to the values read now (review
	 * thread 3), so the panel no longer holds the run's gauge and boards, and through them the run's loop and context.
	 */
	fun stop() {
		timer.stop()
		refresh()
		val frozen = panel.dockSource?.invoke()
		panel.dockSource = frozen?.copy(atRunEnd = true)?.let { values -> { values } }
		reachabilityBoard = null
		panel.refreshDockLines()
	}

	/** Refreshes the line now, as the timer does (a test seam: [stop] is final and freezes the source). */
	internal fun refreshNow() = refresh()

	private fun refresh() {
		panel.refreshDockLines()
		val latest = reachabilityBoard?.latest ?: return
		// One Warnings entry per outage, each with its own T, also for outages that began (and ended) between two
		// refreshes. An outage whose T the board no longer keeps (far more than its bound between two refreshes) is
		// counted but not listed.
		val firstKept = latest.outages - latest.outageStarts.size
		while (listedOutages < latest.outages) {
			latest.outageStarts.getOrNull(listedOutages - firstKept)?.let(onUnreachable)
			listedOutages++
		}
	}

	companion object {
		/** How often the line is refreshed while a run is going. */
		const val DEFAULT_INTERVAL_MILLIS: Int = 500
	}
}

/** Whether this run scope is an LLM run: its model-profile holder started the run's one read (Issue #1626). */
private fun Scope.isLlmRun(): Boolean = getOrNull<ModelProfileHolder>()?.isStarted == true
