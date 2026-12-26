/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.ports.EnvHoldWorld
import cz.vutbr.fit.interlockSim.ports.HoldOutcome
import cz.vutbr.fit.interlockSim.ports.HoldWorld
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
import org.koin.core.component.get
import kotlin.test.Test

/**
 * The hold table of [DefaultTrainLifecyclePort] is per run (Issue #1483, final stack review M1): a GUI Stop and
 * Start runs the same context again, so a hold left at the end of run 1 must not reach run 2, and a run end
 * forgets the hold without touching its signal.
 *
 * `vyhybna.xml`, one context run twice. A `ShuntingLoop` process does not step a second time, so each run has a
 * loop of its own, with no dispatcher (no train moves and nothing is reserved). The port is subscribed to the
 * context's run ends as the production constructor subscribes it; its world is the context's [EnvHoldWorld]
 * with two reads stubbed: the train `T1` is active, and its hold signal is `zB`. In each run `T1` is held
 * `OnRelease` at control step [HOLD_TICK]: a hold that never ends by itself, so it is in the table at the end.
 */
class HoldTablePerRunTest : CommonKoinTestBase() {
	/** Runs [context] once with a fresh loop that holds `T1` at [HOLD_TICK]; the outcome of that hold. */
	private fun runHoldingT1(
		context: DefaultSimulationContext,
		port: DefaultTrainLifecyclePort
	): HoldOutcome? {
		val loop = ShuntingLoop(context, END_TIME)
		loop.holdEvaluator = port
		var outcome: HoldOutcome? = null
		loop.controlStepListener =
			ControlStepListener {
				if (loop.getLatestObservation().tick == HOLD_TICK) outcome = port.hold(TRAIN, HoldRelease.OnRelease)
			}
		context.setMainProcess(loop)
		context.run()
		return outcome
	}

	@Test
	fun `a hold of run 1 is forgotten at its end without touching its signal and run 2 holds again`() {
		val context: DefaultSimulationContext =
			CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked()
		context.getInOuts()
		val envWorld = EnvHoldWorld(context, { emptyList() }, DefaultNetworkActuatorPort(context))
		val world =
			object : HoldWorld by envWorld {
				override fun isActive(train: String): Boolean = train == TRAIN

				override fun holdSignalOf(train: String): String? = SIGNAL.takeIf { train == TRAIN }
			}
		val port = DefaultTrainLifecyclePort(world, { error("no far-side check here") }, { RouteTable.EMPTY }, context)
		val signal = context.cellsOfType<DynamicRailSemaphore>().single { it.name == SIGNAL }

		assertThat(runHoldingT1(context, port), name = "run 1's hold").isEqualTo(HoldOutcome.Accepted)

		assertThat(port.isHeld(TRAIN), name = "run 1's hold after its run end").isFalse()
		assertThat(signal.signal, name = "a run end does not clear the held signal").isEqualTo(Signal.STOP)

		assertThat(runHoldingT1(context, port), name = "run 2's own hold").isEqualTo(HoldOutcome.Accepted)
		assertThat(port.isHeld(TRAIN), name = "run 2's hold after its run end").isFalse()
	}

	private companion object {
		const val TRAIN = "T1"
		const val SIGNAL = "zB"
		const val HOLD_TICK = 2L
		const val END_TIME = 20L
	}
}
