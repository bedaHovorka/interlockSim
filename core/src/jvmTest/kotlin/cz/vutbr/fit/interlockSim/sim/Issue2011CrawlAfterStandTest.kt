/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Issue #2011: a train that starts after a stand does not crawl through a long block.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isGreaterThan
import assertk.assertions.isLessThan
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotEmpty
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.domain.SERVICE_BRAKING_DECELERATION_MPS2
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.LayoutVariants
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.component.get

/**
 * A whole run on two passing loops with 1500 m of single track between them, with the synchronous dispatcher and its
 * default train policy. Until Issue #2011 the policy answered every STOP ahead with a target speed of zero, which
 * replaced the approach that the engine was driving: the train kept the 0.3 m/s it had two seconds after its start.
 */
@Tag("integration-test")
@DisplayName("A train does not crawl through a long block after a stand (Issue #2011)")
class Issue2011CrawlAfterStandTest : KoinTestBase() {
	private data class Sample(
		val time: Double,
		val velocity: Double,
		val aspect: Signal?,
		val distance: Double
	)

	/** One leg run from a stand towards a distant STOP: the samples from the stand to the next stand or aspect change. */
	private class Start(
		val train: String,
		val samples: List<Sample>
	) {
		val start: Sample get() = samples.first()
		val end: Sample get() = samples.last()

		override fun toString(): String = "$train from $start to $end"
	}

	private fun samplesOfARun(): Map<String, List<Sample>> {
		val context =
			CommonTestFixtures.parseSimulationContext(LayoutVariants.twoLoopsInSeries(LINK_METRES), get()).tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, END_TIME)
		loop.installStallDeferral()
		wireSynchronousDispatcher(context, loop)
		val samples = mutableMapOf<String, MutableList<Sample>>()
		val sampler =
			object : LoopProcess() {
				override suspend fun iteration() {
					loop.getApprovedTrains().forEach { train ->
						samples.getOrPut(train.name) { mutableListOf() } +=
							Sample(
								time(),
								train.getVelocity(),
								train.signalAheadAspect,
								train.distanceToSignalAhead()
							)
					}
				}

				override suspend fun interLoopSleep() {
					hold(SAMPLE_PERIOD)
				}
			}
		val dispatcherStep = loop.controlStepListener
		var sampling = false
		loop.controlStepListener =
			ControlStepListener {
				if (!sampling) Process.activate(sampler)
				sampling = true
				dispatcherStep?.onControlStep()
			}
		context.setMainProcess(loop)
		context.run()
		return samples
	}

	private fun startsTowardsADistantStop(samples: Map<String, List<Sample>>): List<Start> =
		samples.flatMap { (train, all) ->
			all.indices
				.filter { i ->
					i > 0 && all[i - 1].velocity == 0.0 && all[i].velocity > 0.0 &&
						all[i].aspect == Signal.STOP && all[i].distance in STOP_AHEAD_METRES
				}.map { from ->
					val leg = all.drop(from)
					val last = leg.indexOfFirst { it.velocity == 0.0 || it.aspect != Signal.STOP }
					Start(train, if (last < 0) leg else leg.take(last + 1))
				}
		}

	@Test
	fun `a train that starts towards a distant STOP runs at a normal speed up to the signal`() {
		val samples = samplesOfARun()
		val starts = startsTowardsADistantStop(samples)
		// The signal clears in front of most of these trains, so a leg that came this close to it counts as complete.
		val complete = starts.filter { it.end.velocity == 0.0 || it.end.distance < ARRIVAL_METRES }
		assertThat(complete, name = "complete legs towards a distant STOP").isNotEmpty()

		starts
			.filter { it.end.time - it.start.time >= RUN_UP_SECONDS }
			.forEach { start ->
				val fastest = start.samples.filter { it.time <= start.start.time + RUN_UP_SECONDS }.maxOf { it.velocity }
				assertThat(fastest, name = "fastest speed in the first $RUN_UP_SECONDS s, $start").isGreaterThan(RUN_UP_SPEED)
			}
		starts.forEach { start ->
			assertThat(start.end.time - start.start.time, name = "seconds of the leg, $start")
				.isLessThanOrEqualTo(STAND_FACTOR * start.start.distance / LINE_SPEED)
			val worst = start.samples.zipWithNext { a, b -> a.velocity - b.velocity }.maxOrNull() ?: 0.0
			assertThat(worst, name = "largest speed loss between two samples, $start")
				.isLessThan(SERVICE_BRAKING_DECELERATION_MPS2 * SAMPLE_PERIOD + SPEED_TOLERANCE)
		}
	}

	private companion object {
		const val LINK_METRES = 1500.0
		const val END_TIME = 1200L
		const val SAMPLE_PERIOD = 0.1
		const val LINE_SPEED = 24.0
		val STOP_AHEAD_METRES = 500.0..3000.0
		const val RUN_UP_SECONDS = 60.0
		const val RUN_UP_SPEED = 5.0

		/** The signal of the next leg can clear while the train covers the last metres. */
		const val ARRIVAL_METRES = 5.0

		/** From the start to the stand at most this many times distance / line speed. */
		const val STAND_FACTOR = 5.0
		const val SPEED_TOLERANCE = 0.1
	}
}
