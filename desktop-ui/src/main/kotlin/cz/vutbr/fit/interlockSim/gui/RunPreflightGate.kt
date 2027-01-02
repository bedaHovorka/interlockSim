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
				JOptionPane.showMessageDialog(owner, multiLineText(message, 8), TITLE, JOptionPane.ERROR_MESSAGE)
			}
	}
}

/**
 * The GUI side of the LLM run preflight (Issue #1626): a Start of an LLM run (its [ModelProfileHolder] started the
 * run's one read) first runs [LlmRunPreflight.check] on a worker thread, never on the EDT; back on the EDT it either
 * starts the run or hands the failure message to the presenter, and then no run starts. A run with no LLM starts at
 * once, as before.
 *
 * **One request at a time.** Each preflight is a request with its own generation. [cancel] (a Stop, a context
 * replaced) ends the pending one: its verdict, when it comes, is dropped with no dialog and no start, and a new
 * Start may run its own preflight at once.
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
	/** The generation of the newest request; a verdict of an older one is stale. EDT only. */
	private var generation: Long = 0L

	/** `true` while a preflight runs: a second Start meanwhile is refused by the caller. EDT only. */
	var isPending: Boolean = false
		private set

	/**
	 * Calls [start] for [context] once its preflight passed (at once for a run with no LLM). On a failure the
	 * presenter shows the message, no run starts, and then [onRefused] runs: the frame enables Start again, which
	 * builds a fresh context with a fresh `/api/show` read. EDT only.
	 */
	fun startAfterPreflight(
		context: SimulationContext,
		onRefused: () -> Unit = {},
		start: () -> Unit
	) {
		if (context.scope.getOrNull<ModelProfileHolder>()?.isStarted != true) {
			start()
			return
		}
		val request = ++generation
		isPending = true
		worker {
			// Issue #2015: stays when the check ends with an Error, which is not caught; the wait ends all the same.
			var verdict: PreflightVerdict? = PreflightVerdict.Failed(CHECK_ENDED_WITH_ERROR)
			try {
				verdict = check(context.scope)
			} catch (e: Exception) {
				logger.error(e) { "The LLM run preflight could not run" }
				verdict = PreflightVerdict.Failed("LLM preflight failed: ${e.message ?: e.javaClass.simpleName}")
			} finally {
				val result = verdict
				toEdt { complete(request, result, onRefused, start) }
			}
		}
	}

	/**
	 * Ends the pending preflight, if any (a Stop, a context replaced): its verdict will be dropped. Returns whether
	 * one was pending. EDT only.
	 */
	fun cancel(): Boolean {
		val wasPending = isPending
		generation++
		isPending = false
		return wasPending
	}

	private fun complete(
		request: Long,
		verdict: PreflightVerdict?,
		onRefused: () -> Unit,
		start: () -> Unit
	) {
		if (request != generation) {
			logger.info { "A cancelled LLM run preflight finished; its verdict is dropped" }
			return
		}
		isPending = false
		if (verdict is PreflightVerdict.Failed) {
			logger.error { "${verdict.message} No run started." }
			presenter.present(verdict.message)
			onRefused()
		} else {
			start()
		}
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		private const val CHECK_ENDED_WITH_ERROR = "LLM preflight failed: the check ended with an error; see the log"

		/** The name of the thread that runs a preflight. */
		const val WORKER_THREAD_NAME: String = "llm-run-preflight"
	}
}
