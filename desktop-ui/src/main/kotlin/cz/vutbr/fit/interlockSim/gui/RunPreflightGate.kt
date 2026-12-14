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
import cz.vutbr.fit.interlockSim.dispatcher.LlmRunPreflight
import cz.vutbr.fit.interlockSim.dispatcher.ModelProfileHolder
import cz.vutbr.fit.interlockSim.dispatcher.PreflightVerdict
import io.github.oshai.kotlinlogging.KotlinLogging
import org.koin.core.scope.Scope
import java.awt.Component
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

/** Shows the message of a failed LLM run preflight to the operator (Issue #1626). Called on the EDT. */
fun interface PreflightFailurePresenter {
	/** Shows [message], the preflight's English line with the next step. */
	fun present(message: String)

	companion object {
		/** The dialog title. */
		const val TITLE: String = "LLM preflight failed"

		/** The production presenter: an error dialog over [owner]. */
		fun dialog(owner: Component?): PreflightFailurePresenter =
			PreflightFailurePresenter { message ->
				JOptionPane.showMessageDialog(owner, message, TITLE, JOptionPane.ERROR_MESSAGE)
			}
	}
}

/**
 * The GUI side of the LLM run preflight (Issue #1626): a Start of an LLM run (its [ModelProfileHolder] started the
 * run's one read) first runs [LlmRunPreflight.check] on a worker thread, never on the EDT; back on the EDT it either
 * starts the run or hands the failure message to the presenter, and then no run starts. A run with no LLM starts at
 * once, as before.
 *
 * EDT only, except the [check] on the worker.
 *
 * @param presenter shows a failure (on the EDT)
 * @param worker runs the check off the EDT; the default is a daemon thread per check
 * @param toEdt hands the verdict back to the EDT
 * @param check the preflight; [LlmRunPreflight.check] in production
 * @since Issue #1626 (Goal 9B SP10.6)
 */
internal class RunPreflightGate(
	private val presenter: PreflightFailurePresenter,
	private val worker: (
		Runnable
	) -> Unit = { task -> Thread(task, WORKER_THREAD_NAME).apply { isDaemon = true }.start() },
	private val toEdt: (() -> Unit) -> Unit = { SwingUtilities.invokeLater(it) },
	private val check: (Scope) -> PreflightVerdict? = LlmRunPreflight::check
) {
	/** `true` while a preflight runs: a second Start meanwhile is refused by the caller. EDT only. */
	var isPending: Boolean = false
		private set

	/** Calls [start] for [context] once its preflight passed (at once for a run with no LLM). EDT only. */
	fun startAfterPreflight(
		context: SimulationContext,
		start: () -> Unit
	) {
		if (context.scope.getOrNull<ModelProfileHolder>()?.isStarted != true) {
			start()
			return
		}
		isPending = true
		worker {
			val verdict =
				try {
					check(context.scope)
				} catch (e: Exception) {
					logger.error(e) { "The LLM run preflight could not run" }
					PreflightVerdict.Failed("LLM preflight failed: ${e.message ?: e.javaClass.simpleName}")
				}
			toEdt {
				isPending = false
				if (verdict is PreflightVerdict.Failed) {
					logger.error { "${verdict.message} No run started." }
					presenter.present(verdict.message)
				} else {
					start()
				}
			}
		}
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/** The name of the thread that runs a preflight. */
		const val WORKER_THREAD_NAME: String = "llm-run-preflight"
	}
}
