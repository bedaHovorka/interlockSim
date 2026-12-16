/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Issue #1640: a station track shorter than the train is never reserved.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.runSampled
import org.koin.core.component.get
import kotlin.test.Test

/**
 * `ShuntingLoop` with a station track shorter than its trains (traffic-simulation-expert ruling on #1640, fork B):
 * vyhybna with `k1` cut to 30 m and the generator's 40 m trains. The shell lists both signals of `k1` in
 * [BlockInputObservation.tooShortVia], the control arm never reserves `k1`, and every train runs through `k2`. The
 * same run on the shipped 100 m tracks reports no too-short signal and uses `k1`, so the filter is what keeps it free.
 */
class ShuntingLoopLengthFilterTest : CommonKoinTestBase() {
	private companion object {
		const val END_TIME: Long = 900L
		const val TRAINS: Int = 3
		const val SEED: Long = 0L
		const val SHORT_LENGTH: String = "30.0"
		const val K1_BLOCK: String = """fromX="16" fromY="8" toX="25" toY="8" fromSegment="F" toSegment="A" length="""
	}

	private class Seen(
		val tooShort: MutableSet<String> = mutableSetOf(),
		var k1Used: Boolean = false
	)

	private fun run(xml: String): Pair<Seen, ShuntingLoop> {
		val ctx: DefaultSimulationContext = CommonTestFixtures.parseSimulationContext(xml, get()).tracked()
		ctx.getInOuts()
		val loop = ShuntingLoop(ctx, END_TIME, seed = SEED, maxTrains = TRAINS)
		wireSynchronousDispatcher(ctx, loop)
		val k1 =
			Station
				.from(ctx)
				.platformTracks
				.single { it.name == "k1" }
				.block
		val step = checkNotNull(loop.controlStepListener)
		val seen = Seen()
		loop.controlStepListener =
			ControlStepListener {
				(loop.getInnerBlockInputs() + loop.getOuterBlockInputs()).forEach { seen.tooShort += it.tooShortVia }
				step.onControlStep()
				if (k1.getState() != TrackFacility.State.FREE) seen.k1Used = true
			}
		ctx.setMainProcess(loop)
		runSampled(ctx) { }
		return seen to loop
	}

	@Test
	fun `a station track shorter than the train is never reserved and the trains run through the other one`() {
		val shortK1 = NetworkResources.VYHYBNA_XML.replace("$K1_BLOCK\"100.0\"", "$K1_BLOCK\"$SHORT_LENGTH\"")
		check(shortK1 != NetworkResources.VYHYBNA_XML) { "the vyhybna fixture changed; the short-track edit missed" }

		val (seen, loop) = run(shortK1)

		assertThat(seen.tooShort, name = "signals listed as too short").containsExactlyInAnyOrder(*k1Signals(shortK1))
		assertThat(seen.k1Used, name = "k1 reserved or occupied").isEqualTo(false)
		assertThat(loop.getTrainsExited(), name = "trains exited through k2").isGreaterThan(0)
	}

	@Test
	fun `on the shipped tracks nothing is too short and k1 is used`() {
		val (seen, _) = run(NetworkResources.VYHYBNA_XML)

		assertThat(seen.tooShort, name = "signals listed as too short").isEmpty()
		assertThat(seen.k1Used, name = "k1 reserved or occupied").isTrue()
	}

	/** The names of the two signals that bound `k1`, read from the topology of [xml]. */
	private fun k1Signals(xml: String): Array<String> {
		val ctx: DefaultSimulationContext = CommonTestFixtures.parseSimulationContext(xml, get()).tracked()
		ctx.getInOuts()
		return Station
			.from(ctx)
			.platformTracks
			.single { it.name == "k1" }
			.signals
			.map { it.name }
			.toTypedArray()
	}
}
