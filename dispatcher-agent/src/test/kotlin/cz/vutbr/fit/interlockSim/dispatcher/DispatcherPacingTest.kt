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
import assertk.assertions.isCloseTo
import assertk.assertions.isEqualTo
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * The R10 pacing rate (Issue #1618): paced rate = clamp((K − 0.5) × Δ / p95, minimum, user speed), recomputed at most
 * once per control step; the effective rate is the smaller of the user's speed and the paced rate.
 */
@DisplayName("DispatcherPacing: the ruled rate formula (Issue #1618)")
class DispatcherPacingTest {
	private companion object {
		const val EPS = 1e-9
		const val STEP = 2.0
	}

	@Test
	fun `a p95 of 7_5 wall seconds gives 0_4x`() {
		val pacing = DispatcherPacing(p95Seconds = { 7.5 }, minimumSpeed = 0.1)

		assertThat(pacing.effectiveRate(STEP, userSpeed = 1.0)).isCloseTo(0.4, EPS)
		assertThat(pacing.pacedRate).isNotNull().isCloseTo(0.4, EPS)
		assertThat(pacing.followedP95Seconds).isEqualTo(7.5)
	}

	@Test
	fun `the paced rate is clamped to the minimum and to the user's speed`() {
		val slowModel = DispatcherPacing(p95Seconds = { 300.0 }, minimumSpeed = 0.1)
		assertThat(slowModel.effectiveRate(STEP, userSpeed = 1.0)).isCloseTo(0.1, EPS)

		val fastModel = DispatcherPacing(p95Seconds = { 0.1 }, minimumSpeed = 0.1)
		assertThat(fastModel.effectiveRate(STEP, userSpeed = 2.0)).isCloseTo(2.0, EPS)
		assertThat(fastModel.pacedRate).isNotNull().isCloseTo(2.0, EPS)
	}

	@Test
	fun `the rate changes at most once per control step`() {
		var p95 = 7.5
		val pacing = DispatcherPacing(p95Seconds = { p95 }, minimumSpeed = 0.1)
		assertThat(pacing.effectiveRate(0.5, userSpeed = 1.0)).isCloseTo(0.4, EPS)

		p95 = 3.0
		// 0.5 + 0.5 + 0.5 = 1.5 simulated seconds since the recompute: still inside one control step.
		repeat(3) { assertThat(pacing.effectiveRate(0.5, userSpeed = 1.0)).isCloseTo(0.4, EPS) }
		// The step is full (2.0 s): the next call recomputes, 1.5 × 2 / 3 = 1.0.
		assertThat(pacing.effectiveRate(0.5, userSpeed = 1.0)).isCloseTo(1.0, EPS)
	}

	@Test
	fun `the effective rate is never above the user's speed, also when the user slows down between steps`() {
		val pacing = DispatcherPacing(p95Seconds = { 7.5 }, minimumSpeed = 0.1)
		assertThat(pacing.effectiveRate(0.1, userSpeed = 1.0)).isCloseTo(0.4, EPS)

		// The user slows down inside the control step: the effective rate follows at once, the paced rate stays.
		val effective = pacing.effectiveRate(0.1, userSpeed = 0.2)
		assertThat(effective).isCloseTo(0.2, EPS)
		assertThat(effective).isLessThanOrEqualTo(0.2)
		assertThat(pacing.pacedRate).isNotNull().isCloseTo(0.4, EPS)
	}

	@Test
	fun `a source that never publishes paces nothing below the user's speed and never below the minimum`() {
		val pacing = DispatcherPacing(p95Seconds = { null }, minimumSpeed = 0.25)

		repeat(5) { assertThat(pacing.effectiveRate(STEP, userSpeed = 1.0)).isCloseTo(1.0, EPS) }
		assertThat(pacing.effectiveRate(STEP, userSpeed = 0.25)).isCloseTo(0.25, EPS)
		assertThat(pacing.pacedRate).isNull()
		assertThat(pacing.followedP95Seconds).isNull()
	}

	@Test
	fun `a p95 of zero paces at the user's speed`() {
		val pacing = DispatcherPacing(p95Seconds = { 0.0 }, minimumSpeed = 0.1)

		assertThat(pacing.effectiveRate(STEP, userSpeed = 3.0)).isCloseTo(3.0, EPS)
	}

	@Test
	fun `the figures count each control step's rate and the simulated seconds at the minimum`() {
		var p95 = 30.0
		val pacing = DispatcherPacing(p95Seconds = { p95 }, minimumSpeed = 0.1)
		pacing.effectiveRate(STEP, userSpeed = 1.0) // 3 / 30 = 0.1: at the minimum
		pacing.effectiveRate(STEP, userSpeed = 1.0)
		p95 = 7.5
		pacing.effectiveRate(STEP, userSpeed = 1.0) // 0.4

		val figures = pacing.figures()
		assertThat(figures.pacingRateDistribution).isEqualTo(mapOf("0.10" to 2L, "0.40" to 1L))
		assertThat(figures.secondsAtMinimumSpeed).isCloseTo(4.0, EPS)
	}

	@Test
	fun `rates that round to one two-decimal key are summed, and the keys stay in numeric order`() {
		var p95 = 7.5
		val pacing = DispatcherPacing(p95Seconds = { p95 }, minimumSpeed = 0.1)
		pacing.effectiveRate(STEP, userSpeed = 20.0) // 3 / 7.5 = 0.4
		p95 = 7.47
		pacing.effectiveRate(STEP, userSpeed = 20.0) // 3 / 7.47 = 0.4016: also "0.40"
		p95 = 0.3
		pacing.effectiveRate(STEP, userSpeed = 20.0) // 3 / 0.3 = 10.0
		p95 = 1.5
		pacing.effectiveRate(STEP, userSpeed = 20.0) // 3 / 1.5 = 2.0

		val distribution = pacing.figures().pacingRateDistribution
		assertThat(distribution).isEqualTo(mapOf("0.40" to 2L, "2.00" to 1L, "10.00" to 1L))
		assertThat(distribution.keys.toList(), name = "key order").isEqualTo(listOf("0.40", "2.00", "10.00"))
	}

	@Test
	fun `time at a user's speed below the paced minimum is not time at the minimum speed`() {
		val pacing = DispatcherPacing(p95Seconds = { 300.0 }, minimumSpeed = 0.25)
		pacing.effectiveRate(STEP, userSpeed = 0.1) // paced 0.25, applied the user's 0.1
		pacing.effectiveRate(STEP, userSpeed = 0.1)

		assertThat(pacing.figures().secondsAtMinimumSpeed).isCloseTo(0.0, EPS)
	}
}
