/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Issue #1976: a long wait behind a moving train does not stop a MultiTrainLoop run.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.junit.jupiter.api.Test
import org.koin.core.component.get

/**
 * [MultiTrainLoop] reserves the whole route before a train starts, so a waiting train never stands in
 * `Train.waitForPathOrReportStall`. Its own stop is the knot search of the watchdog (Issue #1270): every route of every
 * member blocked by a member. A route blocked by a moving train rules that out, so the loop follows the rule of Issue
 * #1976 without a change. This test pins it on `vyhybna.xml` with a 4000 m entry block at A.
 */
class MultiTrainLoopNormalWaitTest : KoinTestBase() {
	@Test
	fun `trains that wait over 180 s for a moving train enter and leave`() {
		val xml = NetworkResources.vyhybnaWithEntryBlockA(ENTRY_BLOCK_METRES)
		val context = CommonTestFixtures.parseSimulationContext(xml, get()).tracked()
		context.getInOuts()
		val trains = listOf("A" to "B", "B" to "A", "A" to "B")
		val loop =
			MultiTrainLoop(
				context,
				END_TIME,
				trains.mapIndexed { index, (from, to) -> MultiTrainLoop.TrainSpec(from, to, index.toDouble(), TRAIN_METRES) }
			)
		context.setMainProcess(loop)

		context.run()

		assertThat(loop.getRetryActivationTimes().first(), name = "the first retry of a waiting train")
			.isGreaterThan(WAIT_BEGINS + Train.OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS)
		assertThat(loop.getTrainsExited(), name = "trains that left").isEqualTo(trains.size)
		assertThat(context.runEnd.value?.failure, name = "failure").isNull()
	}

	private companion object {
		const val ENTRY_BLOCK_METRES = 4000.0
		const val TRAIN_METRES = 40.0
		const val END_TIME = 3000L

		/** The entry time of the last train: every wait has begun by then. */
		const val WAIT_BEGINS = 2.0
	}
}
