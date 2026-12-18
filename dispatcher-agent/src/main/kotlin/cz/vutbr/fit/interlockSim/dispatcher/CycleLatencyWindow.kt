/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import cz.vutbr.fit.interlockSim.dispatcher.planner.PlannerTickListener
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.TimeoutNoOpCause
import kotlin.math.ceil

/**
 * The rolling p95 cycle latency the dispatcher thread publishes for the pacing controller (Issue #1618, ADR part 1
 * §4), as one atomic value ([p95Seconds]).
 *
 * The window holds the last [WINDOW_SIZE] cycles that made a model call: a success, a cut or empty answer, or a
 * deadline miss, counted at the deadline ([deadlineSeconds]). Every sample is capped at the deadline, so a timeout
 * after a partial emission (an actions cycle measured past the deadline) counts at the deadline too. `TRANSPORT` cycles (#1635) and breaker-open cycles
 * (#1413, `CIRCUIT_OPEN`) are left out and do not move the value, so a down Ollama does not speed the simulation up
 * and then meet a slow model after the breaker closes. A cycle that reports no latency made no model call and is
 * left out too. Until the window holds [WINDOW_SIZE] cycles, the profile's expected p95 ([expectedP95Seconds]) fills
 * the empty slots; without one, the p95 is that of the cycles seen, and `null` before the first.
 *
 * Fed on the dispatcher thread as a [PlannerTickListener] of the LLM planner; read lock-free from the simulation
 * thread.
 *
 * @since Issue #1618 (Goal 9B SP6.4)
 */
class CycleLatencyWindow(
	private val expectedP95Seconds: Double?,
	private val deadlineSeconds: Double
) : PlannerTickListener {
	private val samples = ArrayDeque<Double>(WINDOW_SIZE)

	@Volatile
	private var published: Double? = expectedP95Seconds

	/** The latest published p95 cycle latency in wall seconds, or `null` when none is known. Never waits. */
	fun p95Seconds(): Double? = published

	override fun onTick(record: TickRecord) {
		val latency = latencyOf(record) ?: return
		val next =
			synchronized(samples) {
				if (samples.size == WINDOW_SIZE) samples.removeFirst()
				samples.addLast(latency)
				p95Of(samples + List(WINDOW_SIZE - samples.size) { expectedP95Seconds }.filterNotNull())
			}
		published = next
	}

	/** The window value of [record] in wall seconds, or `null` for a cycle the window leaves out. */
	private fun latencyOf(record: TickRecord): Double? {
		val measured = record.latencyMs ?: return null
		return when (record.timeoutNoOpCause) {
			TimeoutNoOpCause.TRANSPORT, TimeoutNoOpCause.CIRCUIT_OPEN -> null
			TimeoutNoOpCause.DEADLINE_MISS -> deadlineSeconds
			else -> (measured / MILLIS_PER_SECOND).coerceAtMost(deadlineSeconds)
		}
	}

	companion object {
		/** The cycles the window holds (ADR part 1 §4; agent-architect, 2026-12-12). */
		const val WINDOW_SIZE: Int = 20

		private const val MILLIS_PER_SECOND = 1000.0
		private const val P95 = 0.95

		/** The nearest-rank p95, the convention of the run record's `latencyP95Ms`. */
		private fun p95Of(values: List<Double>): Double? {
			if (values.isEmpty()) return null
			val sorted = values.sorted()
			return sorted[ceil(P95 * sorted.size).toInt().coerceIn(1, sorted.size) - 1]
		}
	}
}
