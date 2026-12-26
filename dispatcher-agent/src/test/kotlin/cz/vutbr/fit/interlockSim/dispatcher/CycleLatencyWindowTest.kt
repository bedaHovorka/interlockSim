/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.TimeoutNoOpCause
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * The rolling p95 cycle latency the dispatcher thread publishes for the pacing controller (Issue #1618): the last 20
 * cycles that made a model call; `TRANSPORT` and breaker-open cycles are left out; a deadline miss counts at the
 * deadline; the profile's expected p95 fills the empty slots.
 */
@DisplayName("CycleLatencyWindow: the rolling p95 of model-call cycles (Issue #1618)")
class CycleLatencyWindowTest {
	private fun success(latencyMs: Long) = TickRecord(TickOutcome.LLM_ACTIONS, simTime = 0.0, latencyMs = latencyMs)

	private fun silent(
		cause: TimeoutNoOpCause,
		latencyMs: Long?
	) = TickRecord(TickOutcome.TIMEOUT_NOOP, simTime = 0.0, timeoutNoOpCause = cause, latencyMs = latencyMs)

	@Test
	fun `nothing published without cycles and without an expected p95`() {
		assertThat(CycleLatencyWindow(expectedP95Seconds = null, deadlineSeconds = 30.0).p95Seconds()).isNull()
	}

	@Test
	fun `the expected p95 fills the empty slots of the window`() {
		val window = CycleLatencyWindow(expectedP95Seconds = 36.0, deadlineSeconds = 330.0)
		assertThat(window.p95Seconds()).isEqualTo(36.0)

		repeat(19) { window.onTick(success(5_000)) }
		// 19 cycles of 5 s and one slot filled with 36 s: the nearest-rank p95 of 20 values is rank ceil(0.95 × 20) =
		// 19 of the sorted values, 5 s.
		assertThat(window.p95Seconds()).isEqualTo(5.0)
	}

	@Test
	fun `the window holds the last 20 model-call cycles`() {
		val window = CycleLatencyWindow(expectedP95Seconds = null, deadlineSeconds = 60.0)
		repeat(20) { window.onTick(success(50_000)) }
		repeat(20) { window.onTick(success(2_000)) }

		assertThat(window.p95Seconds()).isEqualTo(2.0)
	}

	@Test
	fun `TRANSPORT and breaker-open cycles do not move the p95`() {
		val window = CycleLatencyWindow(expectedP95Seconds = null, deadlineSeconds = 60.0)
		repeat(20) { window.onTick(success(7_500)) }

		window.onTick(silent(TimeoutNoOpCause.TRANSPORT, latencyMs = 10))
		window.onTick(silent(TimeoutNoOpCause.CIRCUIT_OPEN, latencyMs = null))

		assertThat(window.p95Seconds()).isEqualTo(7.5)
	}

	@Test
	fun `every deadline miss counts at the deadline and a cut answer at its latency`() {
		val window = CycleLatencyWindow(expectedP95Seconds = null, deadlineSeconds = 30.0)
		window.onTick(silent(TimeoutNoOpCause.DEADLINE_MISS, latencyMs = 31_234))
		assertThat(window.p95Seconds()).isEqualTo(30.0)

		// A timeout after a partial emission (#1585 posts the actions it has) is an LLM_ACTIONS cycle, not a silent
		// one: past the deadline it counts at the deadline too.
		val partial = CycleLatencyWindow(expectedP95Seconds = null, deadlineSeconds = 30.0)
		partial.onTick(success(latencyMs = 45_000))
		assertThat(partial.p95Seconds(), name = "a partial emission past the deadline").isEqualTo(30.0)

		val cut = CycleLatencyWindow(expectedP95Seconds = null, deadlineSeconds = 30.0)
		cut.onTick(silent(TimeoutNoOpCause.THINKING_TRUNCATED, latencyMs = 12_000))
		assertThat(cut.p95Seconds()).isEqualTo(12.0)
	}
}
