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
import cz.vutbr.fit.interlockSim.dispatcher.planner.TrainRefusal
import cz.vutbr.fit.interlockSim.dispatcher.planner.WaitingTrain
import cz.vutbr.fit.interlockSim.ports.denial.DenialClass
import java.util.Locale

/**
 * The published values the dispatcher-dock line shows (Issue #1624): the queue gauge's last sample and the last
 * silent cycle; each `null` until the run publishes one. Since Issue #1626 also whether the LLM run reaches Ollama
 * ([reachability], `null` for a run with no LLM).
 */
data class DispatcherDockValues(
	val queues: DockQueueFigures?,
	val lastSilentCycle: LastSilentCycle?,
	val reachability: LlmReachability? = null,
	/** The trains that wait for the dispatcher, with their last refusal (Issue #1937); `null` when the run has no such values. */
	val waitingTrains: List<WaitingTrain>? = null,
	/** The run ended: these are its last values, and the waiting lines are headed "At run end:" (Issue #1990). */
	val atRunEnd: Boolean = false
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
 * - "Waiting: no train", or "Waiting: not shown for this run" for a run without these values, else one line per waiting train (Issue #1937): "Train #3: refused: all paths blocked (may clear
 *   by itself)", or "Train #3: no refusal recorded" for a train without a refused request.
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

	/** The waiting line while no train waits for the dispatcher. */
	const val NO_WAITING_TRAIN: String = "Waiting: no train"

	/** The waiting line of a run without these values, for example a run without a dispatcher. */
	const val WAITING_UNKNOWN: String = "Waiting: not shown for this run"

	/** How many waiting trains the dock lists; the tooltip lists up to [MAX_WAITING_DETAILS]. */
	const val MAX_WAITING_LINES: Int = 4

	/** How many waiting trains the tooltip lists: an endless run can have a long entry queue (Issue #1977). */
	const val MAX_WAITING_DETAILS: Int = 20

	/** The lines of the [waiting] trains: at most [MAX_WAITING_LINES], and then how many more there are. */
	fun waitingLines(waiting: List<WaitingTrain>?): List<String> =
		listed(waiting, MAX_WAITING_LINES) { "${it.trainId}: ${refusalText(it.refusal)}" }

	/** The first waiting line once the run ended (Issue #1990). */
	const val AT_RUN_END: String = "At run end:"

	/** The [waiting] trains with the full reason of each refusal and its time, for the tooltip. */
	fun waitingDetails(waiting: List<WaitingTrain>?): List<String> =
		listed(waiting, MAX_WAITING_DETAILS) { train ->
			val detail = train.refusal?.let { ", ${simClock(it.simTime)}: ${it.denial.reason()}" }.orEmpty()
			"${train.trainId}: ${refusalText(train.refusal)}$detail"
		}

	private fun listed(
		waiting: List<WaitingTrain>?,
		limit: Int,
		line: (WaitingTrain) -> String
	): List<String> {
		if (waiting == null) return listOf(WAITING_UNKNOWN)
		if (waiting.isEmpty()) return listOf(NO_WAITING_TRAIN)
		val hidden = waiting.size - limit
		val shown = waiting.take(limit).map(line)
		return if (hidden > 0) shown + "and $hidden more waiting" else shown
	}

	private fun refusalText(refusal: TrainRefusal?): String {
		if (refusal == null) return "no refusal recorded"
		val code = refusal.denial.code
		return "refused: ${code.name.lowercase(Locale.ROOT).replace('_', ' ')} (${classText(code.denialClass)})"
	}

	/**
	 * The class of a refusal in words. Only WAIT has a counterpart in ZTP 5/2000 art. 2.1.7 (a condition that needs no
	 * reaction of the operator); there the command stays queued, here it must be sent again. REPLAN and NEVER are our
	 * own: the ZTP condition that the operator acknowledges lets the command go on, a NEVER does not.
	 */
	private fun classText(denialClass: DenialClass): String =
		when (denialClass) {
			DenialClass.WAIT -> "may clear by itself"
			DenialClass.REPLAN -> "needs a new decision"
			DenialClass.NEVER -> "same request fails again"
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
