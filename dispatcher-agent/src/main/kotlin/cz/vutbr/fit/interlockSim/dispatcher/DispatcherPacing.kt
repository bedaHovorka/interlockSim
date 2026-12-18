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

import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.context.SimulationPacing
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The R10 pacing rate of an LLM run (Issue #1618, ADR part 1 §4): the simulation rate that lets the dispatcher keep
 * up without a pause, from the rolling p95 cycle latency the dispatcher thread publishes ([p95Seconds]).
 *
 * **Formula** (traffic-simulation-expert ruling, 2026-12-12): paced rate = clamp((K − 0.5) × Δ / p95, [minimumSpeed],
 * user speed), with K = [LowLevelDrain.STALENESS_BOUND_STEPS] and Δ the control step
 * ([ReplayHeader.CONTROL_STEP_SIM_SECONDS]). A p95 cycle then ends 1.5 steps after its observation, inside the K bound,
 * with half a step left for the routing thread and the drain. The effective rate is the smaller of the user's speed and
 * the paced rate. The paced rate is recomputed at most once per control step of simulated time, so the wall pace has no
 * event-level jitter.
 *
 * **Never waits (C1, C3).** [p95Seconds] is a read of the latest published value; nothing here waits for a command, a
 * cycle or a snapshot, and nothing pauses. **C4:** a recompute settles the rate in a `finally`: a source that throws
 * or has published nothing leaves the rate at its last clamped value, never zero. Before the first published value
 * (no model-call cycle yet and no expected p95 in the profile, e.g. a run whose Ollama is down) nothing is paced below
 * the user's speed. A p95 of zero paces at the user's speed.
 *
 * **A user's speed below the minimum.** The user may set a speed below [minimumSpeed]. The paced rate is then clamped
 * at the minimum (`max(minimumSpeed, userSpeed)` is the clamp's upper bound), the applied rate is the smaller one, the
 * user's speed, and that time is not counted as time at the minimum ([PacingFigures.secondsAtMinimumSpeed]).
 *
 * Driven by the simulation thread ([effectiveRate], through [PacingSimulationController.throttle]); [pacedRate],
 * [followedP95Seconds] and [figures] are safe to read from any thread (the GUI indicator, the run recorder).
 *
 * @param p95Seconds the latest rolling p95 cycle latency in wall seconds, or `null` when none was published
 * @param minimumSpeed the lowest paced rate (a model-profile value, provisional 0.1x)
 * @since Issue #1618 (Goal 9B SP6.4)
 */
class DispatcherPacing(
	private val p95Seconds: () -> Double?,
	val minimumSpeed: Double,
	private val controlStepSimSeconds: Double = ReplayHeader.CONTROL_STEP_SIM_SECONDS,
	private val stalenessBoundSteps: Int = LowLevelDrain.STALENESS_BOUND_STEPS
) {
	init {
		require(minimumSpeed in SimulationPacing.MIN_SPEED..SimulationPacing.MAX_SPEED) {
			"The minimum paced speed must be in [${SimulationPacing.MIN_SPEED}..${SimulationPacing.MAX_SPEED}], " +
				"was $minimumSpeed"
		}
		require(controlStepSimSeconds > 0.0) { "The control step must be > 0, was $controlStepSimSeconds" }
	}

	private val lock = Any()

	@Volatile
	private var pacedRateBacking: Double? = null

	@Volatile
	private var followedP95Backing: Double? = null

	/** Simulated seconds since the last recompute; simulation thread only. */
	private var sinceRecompute: Double = 0.0
	private var recomputed: Boolean = false

	/**
	 * Recomputes (at most one per control step) per applied rate, merged on the two-decimal key so rates that round
	 * to one key are summed, in numeric key order; guarded by [lock].
	 */
	private val rateCounts = sortedMapOf<String, Long>(compareBy { it.toDouble() })

	/** Simulated seconds the effective rate stood at the minimum; guarded by [lock]. */
	private var secondsAtMinimum: Double = 0.0

	/** The latest clamped paced rate, or `null` before a p95 cycle latency was published. */
	val pacedRate: Double? get() = pacedRateBacking

	/** The p95 cycle latency (wall seconds) the latest recompute followed; `null` before a value was published. */
	val followedP95Seconds: Double? get() = followedP95Backing

	/**
	 * Simulation thread: the effective rate at which to throttle the next [simDeltaSeconds] simulated seconds, the
	 * smaller of [userSpeed] and the paced rate. The paced rate is recomputed first when a control step of simulated
	 * time has passed since the last recompute (or none happened yet).
	 */
	fun effectiveRate(
		simDeltaSeconds: Double,
		userSpeed: Double
	): Double {
		val recomputing = !recomputed || sinceRecompute >= controlStepSimSeconds
		if (recomputing) {
			recompute(userSpeed)
			sinceRecompute = 0.0
			recomputed = true
		}
		val delta = max(0.0, simDeltaSeconds)
		sinceRecompute += delta
		val paced = pacedRateBacking
		val rate = if (paced == null) userSpeed else min(userSpeed, paced)
		synchronized(lock) {
			if (recomputing) rateCounts.merge(rateKey(rate), 1L, Long::plus)
			// At the minimum only when the applied rate is the paced minimum, not a user's speed below it.
			if (paced != null && paced <= minimumSpeed + RATE_EPSILON && abs(rate - paced) <= RATE_EPSILON) {
				secondsAtMinimum += delta
			}
		}
		return rate
	}

	/** The run-record figures of this pacing so far (Issue #1618). */
	fun figures(): PacingFigures =
		synchronized(lock) {
			PacingFigures(
				pacingRateDistribution = LinkedHashMap(rateCounts),
				secondsAtMinimumSpeed = secondsAtMinimum
			)
		}

	@Suppress("TooGenericExceptionCaught") // a dead latency source must never stop the run (C4)
	private fun recompute(userSpeed: Double) {
		var next = pacedRateBacking
		try {
			val p95 = p95Seconds()
			if (p95 != null && p95 >= 0.0 && p95.isFinite()) {
				next =
					((stalenessBoundSteps - HALF_STEP) * controlStepSimSeconds / p95)
						.coerceIn(minimumSpeed, max(minimumSpeed, userSpeed))
				followedP95Backing = p95
			}
		} catch (e: Exception) {
			logger.warn(e) { "The p95 cycle latency could not be read; the paced rate stays at $next" }
		} finally {
			pacedRateBacking = next
		}
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/** The half step the formula leaves to the routing thread and the drain. */
		private const val HALF_STEP = 0.5

		private const val RATE_EPSILON = 1e-9

		/** The distribution key of [rate]: two decimals, as the run JSON spells it. */
		fun rateKey(rate: Double): String = String.format(Locale.ROOT, "%.2f", rate)
	}
}

/**
 * The pacing figures of one paced run (Issue #1618), both wall-time-driven and so outside `ReplayOutcome`.
 *
 * @property pacingRateDistribution recomputes of the paced rate (at most one per control step) per applied effective
 *   rate, keyed by the rate with two decimals in numeric order (the form of `drainLagDnDistribution`); rates that
 *   round to one key are summed
 * @property secondsAtMinimumSpeed the **simulated** seconds the applied rate was the paced minimum (a user's speed
 *   below the minimum does not count)
 */
data class PacingFigures(
	val pacingRateDistribution: Map<String, Long>,
	val secondsAtMinimumSpeed: Double
)
