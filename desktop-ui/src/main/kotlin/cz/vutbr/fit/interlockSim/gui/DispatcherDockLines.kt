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

import cz.vutbr.fit.interlockSim.dispatcher.DockQueueFigures
import cz.vutbr.fit.interlockSim.dispatcher.planner.LastSilentCycle
import cz.vutbr.fit.interlockSim.dispatcher.planner.LlmReachability
import java.util.Locale

/**
 * The published values the dispatcher-dock line shows (Issue #1624): the queue gauge's last sample and the last
 * silent cycle; each `null` until the run publishes one. Since Issue #1626 also whether the LLM run reaches Ollama
 * ([reachability], `null` for a run with no LLM).
 */
data class DispatcherDockValues(
	val queues: DockQueueFigures?,
	val lastSilentCycle: LastSilentCycle?,
	val reachability: LlmReachability? = null
)

/**
 * The text of the dispatcher-dock line (Issue #1624, Goal 9B SP10.8), beside the model line of #1587:
 *
 * - "Queues: high n / low m +E e, oldest a steps": n commands handed over to the routing thread and not yet taken, m in
 *   the low-level queue at the drain, e emergency posts (shown only when more than 0; the emergency queue is drained
 *   first at every drain, so it is almost always empty) and the age in control steps of the oldest waiting batch
 *   (shown only when one waits). A rule-based arm has no high-level hand-off and shows "Queues: low m".
 * - "Last cycle: silent (CAUSE) at T=hh:mm:ss, k trains skipped": the silent-cycle cause of #1635, the simulated time
 *   of the cycle and k, the trains the skipped-trains note of #1413 names.
 * - "LLM unreachable since T=hh:mm:ss" (Issue #1626), shown only while the LLM run cannot reach Ollama.
 */
object DispatcherDockLines {
	/** The queue line before a run publishes its first sample. */
	const val QUEUES_EMPTY: String = "Queues: high 0 / low 0"

	/** The last-cycle line before a cycle is silent. */
	const val NO_SILENT_CYCLE: String = "Last cycle: no silent cycle yet"

	private const val SECONDS_PER_MINUTE = 60L
	private const val SECONDS_PER_HOUR = 3_600L

	/** The queue line of [figures]; [QUEUES_EMPTY] for `null`. */
	fun queueLine(figures: DockQueueFigures?): String {
		if (figures == null) return QUEUES_EMPTY
		return buildString {
			append("Queues: ")
			figures.high?.let { append("high ").append(it).append(" / ") }
			append("low ").append(figures.low)
			if (figures.emergency > 0) append(" +E ").append(figures.emergency)
			figures.oldestAgeSteps?.let { append(", oldest ").append(it).append(if (it == 1L) " step" else " steps") }
		}
	}

	/** The last-cycle line of [cycle]; [NO_SILENT_CYCLE] for `null`. */
	fun lastCycleLine(cycle: LastSilentCycle?): String {
		if (cycle == null) return NO_SILENT_CYCLE
		val trains = if (cycle.skippedTrains == 1) "train" else "trains"
		val at = simClock(cycle.simTime)
		return "Last cycle: silent (${cycle.cause.name}) at $at, ${cycle.skippedTrains} $trains skipped"
	}

	/** The text that starts the unreachable line and names its Warnings entry (Issue #1626). */
	const val LLM_UNREACHABLE: String = "LLM unreachable"

	/**
	 * The unreachable line of [reachability] (Issue #1626): "LLM unreachable since T=hh:mm:ss" while the run cannot
	 * reach Ollama, `null` (no line) while it can or for a run with no LLM.
	 */
	fun unreachableLine(reachability: LlmReachability?): String? =
		reachability?.unreachableSince?.let { "$LLM_UNREACHABLE since ${simClock(it)}" }

	/** Simulated [seconds] as "T=hh:mm:ss", whole seconds rounded down. */
	fun simClock(seconds: Double): String {
		val whole = seconds.toLong().coerceAtLeast(0L)
		return String.format(
			Locale.ROOT,
			"T=%02d:%02d:%02d",
			whole / SECONDS_PER_HOUR,
			whole % SECONDS_PER_HOUR / SECONDS_PER_MINUTE,
			whole % SECONDS_PER_MINUTE
		)
	}
}
