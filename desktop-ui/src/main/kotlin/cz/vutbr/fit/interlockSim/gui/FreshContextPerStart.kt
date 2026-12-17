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
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * How a GUI run's context is built again for the next Start (Issue #1585, owner ruling R43): the example with its
 * arguments, or the XML file. Each call builds a fresh context, ready to run.
 */
fun interface RunRecipe {
	/** Builds a fresh simulation context for one run. */
	fun build(): SimulationContext
}

/**
 * The context a GUI Start runs (Issue #1585, owner ruling R43). One context runs once, as a kDisco `Simulation` and
 * the dispatcher runtime do, so a Start after Stop runs a fresh context built from the kept [RunRecipe]. Confined to
 * one thread (the EDT in [Frame]).
 */
class FreshContextPerStart {
	private var recipe: RunRecipe? = null
	private var started: SimulationContext? = null

	/**
	 * The context to start when [current] is shown: [current] itself on its first Start (and [recipe] is kept for
	 * the next one); a fresh context from the kept recipe when [current] has been started already, or [current]
	 * again when there is no recipe. A [recipe] given on a later Start replaces the kept one.
	 */
	fun contextForStart(
		current: SimulationContext,
		recipe: RunRecipe?
	): SimulationContext {
		if (current !== started) {
			this.recipe = recipe
			started = current
			return current
		}
		recipe?.let { this.recipe = it }
		val kept = this.recipe
		if (kept == null) {
			logger.warn { "Start after Stop without a recipe: the context that has already run is started again" }
			return current
		}
		return kept.build().also { started = it }
	}

	/** The recipe kept for the next Start, `null` when none was given (Issue #1585 review: Start again builds it). */
	fun keptRecipe(): RunRecipe? = recipe

	/**
	 * Whether Simulation → "Start again" is enabled (Issue #1585, ruling F4): the [shown] context has run, is not
	 * [running], and a recipe was kept to build the fresh context the next Start runs.
	 */
	fun canStartAgain(
		shown: SimulationContext?,
		running: Boolean
	): Boolean = !running && shown != null && shown === started && recipe != null

	private companion object {
		private val logger = KotlinLogging.logger {}
	}
}
