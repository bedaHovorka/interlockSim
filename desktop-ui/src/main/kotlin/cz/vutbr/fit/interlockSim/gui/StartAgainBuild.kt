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
import java.awt.Component
import java.util.concurrent.ExecutionException
import javax.swing.JOptionPane
import javax.swing.SwingWorker

/**
 * Builds the fresh context of Simulation → "Start again" off the EDT (Issue #1585 review): the kept [RunRecipe] of a
 * file run parses XML and transforms the network (`MenuBar.loadSimulationContext`, whose contract is off-EDT), as
 * Start... does in its own worker. The result is handed back on the EDT.
 */
internal object StartAgainBuild {
	/**
	 * Runs [recipe] in a [SwingWorker]; on the EDT, calls [onBuilt] with the context, or [onFailure] with what the
	 * recipe threw.
	 */
	fun execute(
		recipe: RunRecipe,
		onBuilt: (SimulationContext) -> Unit,
		onFailure: (Throwable) -> Unit
	) {
		object : SwingWorker<SimulationContext, Void>() {
			override fun doInBackground(): SimulationContext = recipe.build()

			override fun done() {
				val built =
					try {
						get()
					} catch (e: ExecutionException) {
						onFailure(e.cause ?: e)
						return
					}
				onBuilt(built)
			}
		}.execute()
	}
}

/**
 * The error dialog of a simulation Start whose context could not be built ([MenuBar] `Start...` and Start again share
 * it), worded as Start...'s. The busy-cursor restore and the log line stay where they are today, at the call sites
 * that have them. EDT only.
 */
internal fun showSimulationStartFailedDialog(
	owner: Component,
	failure: Throwable
) {
	JOptionPane.showMessageDialog(
		owner,
		multiLineText("Failed to start simulation: ${failure.message}\n\nEnsure the file is a valid railway network XML.", 8),
		"Cannot Start Simulation",
		JOptionPane.ERROR_MESSAGE
	)
}
