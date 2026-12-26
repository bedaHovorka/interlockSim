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

import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.ModelProfileHolder
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import javax.swing.SwingUtilities

/**
 * The model line of the dispatcher dock (owner ruling R52, Issue #1587): the model tag an LLM run records in its run
 * JSON and the id of its declared model profile, from the start of the run, before the first cycle.
 *
 * It is read from the profile the LLM example published while it was built: no call to Ollama, nothing read on the
 * simulation thread. When the run's one measured read (`ModelProfileHolder`) completes and does not match the
 * profile, the line says so. A run with no model (a rule-based arm, a replay) shows [NO_MODEL].
 */
object DispatcherModelLine {
	/** The client property of the panel that names its current binding. */
	private val bindingKey = Any()

	/** The line of a run with no model. */
	const val NO_MODEL: String = "Model: none (no model in this run)"

	/** The suffix of a provisional profile. */
	const val PROVISIONAL: String = " (provisional)"

	/** The suffix when the measured Modelfile or `num_predict` differs from the profile. */
	const val MISMATCH: String = " - Ollama reports something the profile does not expect (Modelfile or num_predict)"

	/** The line of a run declared with [profile] (`null` = no model), with [match] the measured comparison. */
	fun of(
		profile: DispatcherModelProfile?,
		match: Boolean? = null
	): String {
		if (profile == null) return NO_MODEL
		val provisional = if (profile.provisional) PROVISIONAL else ""
		val mismatch = if (match == false) MISMATCH else ""
		return "Model: ${profile.derivedTag} - profile ${profile.id}$provisional$mismatch"
	}

	/**
	 * Shows the line of [context] on [panel] now, and again on the event dispatch thread when the measured read of
	 * an LLM run completes with a mismatch, unless [panel] was bound again in between: a late read of an earlier run
	 * never overwrites the line of the run shown now (kotlin-tech-lead Phase 4 F4). Call from the EDT.
	 */
	fun bind(
		panel: DispatcherControlPanel,
		context: DefaultSimulationContext?
	) {
		val binding = Any()
		panel.putClientProperty(bindingKey, binding)
		val profile = context?.scope?.publishedOrNull<DispatcherModelProfile>()
		panel.showModel(of(profile))
		if (profile == null) return
		context.scope.getOrNull<ModelProfileHolder>()?.whenComplete { measured ->
			val match = profile.matches(measured)
			if (match == false) {
				SwingUtilities.invokeLater {
					if (panel.getClientProperty(bindingKey) === binding) panel.showModel(of(profile, match))
				}
			}
		}
	}
}
