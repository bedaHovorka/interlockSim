/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim.metrics

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.runShuntingLoop
import org.koin.core.component.get
import kotlin.test.Test

/**
 * The R40 count is wired by the rule-based arm's own wiring (Issue #1616), so the control arm and `:fast-sim` record
 * it; a bare run whose wiring never asked for it records none.
 */
class ConflictOverlapWiringTest : CommonKoinTestBase() {
	private fun load(xml: String): DefaultSimulationContext =
		CommonTestFixtures.parseSimulationContext(xml, get()).tracked().also { it.getInOuts() }

	private fun DefaultSimulationContext.record(): RunRecord =
		checkNotNull(getMetricsServices().getMetricsCollectionService().runRecord()) { "no run record" }

	@Test
	fun theSynchronousWiringRecordsZeroOnVyhybna() {
		val context = load(NetworkResources.VYHYBNA_XML)
		runShuntingLoop(context, END_TIME)

		assertThat(context.record().conflictOverlaps, name = "vyhybna R40 count").isEqualTo(ConflictOverlapFigures.NONE)
	}

	@Test
	fun theSynchronousWiringRecordsTheCountOnCervenyUjezd() {
		val context = load(NetworkResources.CERVENY_UJEZD_XML)
		runShuntingLoop(context, END_TIME)

		assertThat(context.record().conflictOverlaps, name = "Červený Újezd R40 count").isNotNull()
	}

	/**
	 * A bare `:core` run with no wiring writes no run JSON and records no count; every path that writes a run JSON
	 * wires it (the `sim` mode, every example and every dispatcher wiring of `:desktop-ui`, and `:fast-sim`).
	 */
	@Test
	fun aBareCoreRunThatWritesNoRunJsonRecordsNoCount() {
		val context = load(NetworkResources.VYHYBNA_XML)
		runShuntingLoop(context, END_TIME, wireDispatcher = { _, _ -> })

		assertThat(context.record().conflictOverlaps, name = "R40 count of a bare core run").isNull()
	}

	/** Review finding of #1616: a wiring after the run started has its listener dropped, so it records nothing. */
	@Test
	fun aWiringAfterTheRunStartedRecordsNoCount() {
		val context = load(NetworkResources.VYHYBNA_XML)
		runShuntingLoop(context, END_TIME, wireDispatcher = { _, _ -> })

		wireConflictOverlapCount(context)

		assertThat(context.getMetricsServices().getMetricsCollectionService().hasConflictOverlaps(), name = "recorded")
			.isFalse()
	}

	@Test
	fun aSecondWiringOnOneContextDoesNothing() {
		val context = load(NetworkResources.VYHYBNA_XML)
		val metrics = context.getMetricsServices().getMetricsCollectionService()
		assertThat(metrics.hasConflictOverlaps(), name = "before the wiring").isFalse()

		wireConflictOverlapCount(context)
		wireConflictOverlapCount(context)

		assertThat(metrics.hasConflictOverlaps(), name = "after two wirings").isTrue()
	}

	private companion object {
		const val END_TIME = 120L
	}
}
