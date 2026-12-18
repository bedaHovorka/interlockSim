/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * The direction of the FATAL count cross-check (Issue #1625 review): the in-run capture also sees a FATAL logged as a
 * throwable, which the log scan cannot, so `captured >= scanned` is expected; only `captured < scanned` is a real
 * discrepancy.
 */
@DisplayName("The FATAL count cross-check marks only captured < scanned as a discrepancy (#1625)")
class FatalCountCrossCheckTest {
	private val expected = runWith("expected-run", captured = 3L, scanned = 1L)
	private val discrepant = runWith("discrepant-run", captured = 0L, scanned = 2L)
	private val agreeing = runWith("agreeing-run", captured = 1L, scanned = 1L)

	@Test
	fun `only a run whose in-run count is below its log scan is a discrepancy`() {
		assertThat(listOf(expected, discrepant, agreeing).filter { isFatalCountDiscrepancy(it) })
			.containsExactly(discrepant)
	}

	@Test
	fun `the report lists both directions and marks only the discrepancy`() {
		val sb = StringBuilder()

		appendFatalCountRows(sb, listOf(expected, discrepant, agreeing))
		val text = sb.toString()

		assertThat(text).contains("| RULE_BASED | expected-run | 3 | 1 | expected |")
		assertThat(text).contains("| RULE_BASED | discrepant-run | 0 | 2 | **discrepancy** |")
		assertThat(text).contains("1 run counted fewer FATALs inside the run than its log scan found")
		assertThat(text).doesNotContain("agreeing-run")
	}

	@Test
	fun `a report with differences in the expected direction only says no discrepancy`() {
		val sb = StringBuilder()

		appendFatalCountRows(sb, listOf(expected))

		assertThat(sb.toString()).contains("No run counted fewer FATALs inside the run than its log scan found")
	}

	private fun runWith(
		runId: String,
		captured: Long,
		scanned: Long
	): DispatcherRunSnapshot =
		runSnapshot(runId = runId, loggedFatalSimExceptionCount = scanned)
			.copy(capturedFatalSimExceptionCount = captured)
}
