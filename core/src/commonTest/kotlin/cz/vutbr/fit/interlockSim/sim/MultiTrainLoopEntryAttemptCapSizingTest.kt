/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.7 (Issue #1645): the entry-attempt cap sized from the releases of a peak run.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThanOrEqualTo
import kotlin.test.Test

/**
 * Pins the size of the one release-driven cap, `MultiTrainLoop.maxEntryAttempts`, against the release count it was
 * sized from (Issue #1645, traffic-simulation-expert ruling of 2026-12-14): at least twice the most releases of a run
 * measured on the golden seeds of the Praha peak control arm, never below today's value, and the report threshold of
 * the #1447 LLM arm at half the cap.
 */
class MultiTrainLoopEntryAttemptCapSizingTest {
	@Test
	fun `the entry attempt cap is at least twice the most releases of a peak run`() {
		assertThat(MultiTrainLoop.DEFAULT_MAX_ENTRY_ATTEMPTS)
			.isGreaterThanOrEqualTo(2 * MultiTrainLoop.PEAK_MAX_RELEASES_PER_RUN)
	}

	@Test
	fun `the peak release count is the measured one`() {
		assertThat(MultiTrainLoop.PEAK_MAX_RELEASES_PER_RUN).isEqualTo(642)
	}

	@Test
	fun `the entry attempt cap keeps its value`() {
		assertThat(MultiTrainLoop.DEFAULT_MAX_ENTRY_ATTEMPTS).isEqualTo(3600)
	}

	@Test
	fun `each named cap carries the value of its bound`() {
		assertThat(RetryCap.MAX_ENTRY_ATTEMPTS.limit).isEqualTo(MultiTrainLoop.DEFAULT_MAX_ENTRY_ATTEMPTS)
		assertThat(RetryCap.MAX_ORIGIN_NO_PATH_RETRIES.limit).isEqualTo(Train.MAX_ORIGIN_NO_PATH_RETRIES)
		assertThat(RetryCap.MAX_MID_JOURNEY_NO_PATH_RETRIES.limit).isEqualTo(Train.MAX_MID_JOURNEY_NO_PATH_RETRIES)
	}

	@Test
	fun `the report threshold is half the cap`() {
		RetryCap.entries.forEach { assertThat(it.reportThreshold, name = it.name).isEqualTo(it.limit / 2) }
		assertThat(RetryCap.MAX_ENTRY_ATTEMPTS.reportThreshold).isEqualTo(1800)
	}
}
