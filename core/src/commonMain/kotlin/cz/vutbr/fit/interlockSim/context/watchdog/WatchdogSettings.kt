/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.watchdog

/**
 * The process exit code of a run the engine-liveness trigger ended (Issue #1485, ruling R4), on JVM and native
 * alike. Codes 0, 1 and 2 are taken by the run outcomes (2 is also the usage error), so a sweep can tell a stall
 * from a deadlock or a crash.
 */
const val ENGINE_STALLED_EXIT_CODE: Int = 3

/**
 * The process exit code of an LLM run whose preflight failed (Issue #1626, kotlin-tech-lead ruling of 2026-12-12): the
 * model cannot call tools, or Ollama is down at start. No run started, so no run JSON is written. `example` uses 1 for
 * an early end and 3 for [ENGINE_STALLED_EXIT_CODE], `replay` uses 0-4 and the `aiSweep` usage error is 2; 5 collides
 * with none of them.
 */
const val PREFLIGHT_FAILED_EXIT_CODE: Int = 5

/**
 * The settings of the run watchdog's engine-liveness trigger (Issue #1485, trigger 1; ruling R1 and R4).
 *
 * [DEFAULT] holds the committed values. `:dispatcher-agent`'s `DispatcherRunConfig` reads the same settings
 * from `interlocksim.dispatcher.*` (system property, then the committed properties resource, then these
 * values); `:fast-sim`, which must not depend on `:dispatcher-agent`, uses [DEFAULT]. A parity test keeps the
 * two sets of defaults equal.
 *
 * The trigger fires at a check when the run's wall time W (time while the run is exempt not counted) is past
 * `floorSeconds + Σ (floorSecondsPerSimSecond + margin × pace) × Δsim` and simulated time did not advance since
 * the previous check (`EngineLivenessWatchdog`).
 *
 * @property engineLiveness Whether the trigger is armed. The off switch exists for debugger sessions: a
 *   breakpoint freezes simulated time.
 * @property margin Factor on the pace (wall seconds per simulated second) the run is allowed; it covers sleep
 *   overshoot. Ruling R1: 1.5.
 * @property floorSeconds Fixed wall-time allowance of every run: JIT, GC, machine load. Ruling R1: 120 s.
 * @property floorSecondsPerSimSecond Wall-time allowance per simulated second for the run's own computation;
 *   29 times the worst measured cost (native, 1.73 ms per simulated second). Ruling R1: 0.05 s.
 * @property graceSeconds Wall time a cancelled run has to return before the guard writes the minimal run JSON
 *   and ends the process. Ruling R1: 10 s.
 * @property checkIntervalSeconds Wall time between two checks of the guard. Ruling R1: 1 s.
 * @since Issue #1485 (Goal 9B SP5.12)
 */
data class WatchdogSettings(
	val engineLiveness: Boolean = DEFAULT_ENGINE_LIVENESS,
	val margin: Double = DEFAULT_MARGIN,
	val floorSeconds: Double = DEFAULT_FLOOR_SECONDS,
	val floorSecondsPerSimSecond: Double = DEFAULT_FLOOR_SECONDS_PER_SIM_SECOND,
	val graceSeconds: Double = DEFAULT_GRACE_SECONDS,
	val checkIntervalSeconds: Double = DEFAULT_CHECK_INTERVAL_SECONDS
) {
	init {
		require(margin >= 0.0 && margin.isFinite()) { "margin must be >= 0 and finite, was $margin" }
		require(floorSeconds >= 0.0 && floorSeconds.isFinite()) {
			"floorSeconds must be >= 0 and finite, was $floorSeconds"
		}
		require(floorSecondsPerSimSecond >= 0.0 && floorSecondsPerSimSecond.isFinite()) {
			"floorSecondsPerSimSecond must be >= 0 and finite, was $floorSecondsPerSimSecond"
		}
		require(graceSeconds >= 0.0 && graceSeconds.isFinite()) {
			"graceSeconds must be >= 0 and finite, was $graceSeconds"
		}
		require(checkIntervalSeconds > 0.0 && checkIntervalSeconds.isFinite()) {
			"checkIntervalSeconds must be > 0 and finite, was $checkIntervalSeconds"
		}
	}

	companion object {
		const val DEFAULT_ENGINE_LIVENESS: Boolean = true
		const val DEFAULT_MARGIN: Double = 1.5
		const val DEFAULT_FLOOR_SECONDS: Double = 120.0
		const val DEFAULT_FLOOR_SECONDS_PER_SIM_SECOND: Double = 0.05
		const val DEFAULT_GRACE_SECONDS: Double = 10.0
		const val DEFAULT_CHECK_INTERVAL_SECONDS: Double = 1.0

		/** The committed values of ruling R1 and R4. */
		val DEFAULT: WatchdogSettings = WatchdogSettings()

		/**
		 * The seconds a run end may spend joining its dispatcher thread (Issues #1586, #1673 review), in one place:
		 * the committed [DEFAULT_GRACE_SECONDS] when the run's watchdog settings are not known, else their
		 * [graceSeconds], which is the committed default when the settings carry it.
		 */
		fun joinBoundSeconds(graceSeconds: Double? = null): Double = graceSeconds ?: DEFAULT_GRACE_SECONDS
	}
}
