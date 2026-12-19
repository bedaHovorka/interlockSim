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
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.dispatcherRuntimeOrNull
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleBoard
import javax.swing.Timer

/**
 * Refreshes the dispatcher-dock line of [panel] on a Swing timer (Issue #1624). At the start of a run ([start]) it
 * resolves, once, the run's two published holders: the queue gauge of the context's dispatcher runtime and the
 * silent-cycle board of its cycle history. Each tick then reads their published immutable values, never a queue,
 * never a queue lock and never live simulation state. [stop] refreshes a last time and stops the timer.
 *
 * EDT only.
 *
 * @since Issue #1624 (Goal 9B SP10.8)
 */
internal class DispatcherDockRefresher(
	private val panel: DispatcherControlPanel,
	intervalMillis: Int = DEFAULT_INTERVAL_MILLIS
) {
	private val timer = Timer(intervalMillis) { panel.refreshDockLines() }

	/** Binds the line to the run of [context] (`null`: no run values) and starts refreshing it. */
	fun start(context: SimulationContext?) {
		bind(
			context?.scope?.dispatcherRuntimeOrNull()?.queueGauge,
			context?.scope?.getOrNull<CycleHistory>()?.silentCycleBoard
		)
	}

	/** Binds the line to a run's [gauge] and [board] (either `null`: no such values) and starts refreshing it. */
	internal fun bind(
		gauge: DispatcherQueueGauge?,
		board: SilentCycleBoard?
	) {
		panel.dockSource = { DispatcherDockValues(gauge?.latest, board?.latest) }
		panel.refreshDockLines()
		timer.restart()
	}

	/**
	 * Stops refreshing; the line keeps the run's last values. The source is frozen to the values read now (review
	 * thread 3), so the panel no longer holds the run's gauge and board, and through them the run's loop and context.
	 */
	fun stop() {
		timer.stop()
		val frozen = panel.dockSource?.invoke()
		panel.dockSource = frozen?.let { values -> { values } }
		panel.refreshDockLines()
	}

	companion object {
		/** How often the line is refreshed while a run is going. */
		const val DEFAULT_INTERVAL_MILLIS: Int = 500
	}
}
