/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.runWithItsDispatcher
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * Regression test for the Goal 10 "dispatcher cannot approve any train" root cause: two separate
 * [cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort] instances existed per simulation
 * — one directly constructed in [ExampleRegistry.wireDispatcherAgent] and kept fresh via
 * `loop.snapshotCaptureHook`, and a second, never-refreshed one resolved from the Koin scope
 * (the instance every LLM-callable perception tool actually reads from via
 * [cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory]). Before the fix, the
 * Koin-scoped instance's [NetworkPerceptionPort.snapshot] permanently returned
 * [cz.vutbr.fit.interlockSim.ports.SimulationSnapshot.EMPTY] regardless of simulation state.
 *
 * Invokes the private `createShuntingLoopExample` factory method reflectively (same technique as
 * [ExampleRegistryCollisionWiringTest]), then proves the Koin-resolved [NetworkPerceptionPort] —
 * not a hand-rolled equivalent — reports live train positions during a real run.
 *
 * The run is on the test thread and the snapshot is read from the run's own
 * [SimulationController.throttle], which the run calls on the simulation thread before each kernel event
 * (Issue #1929). The loop publishes at most one snapshot per event, so none can fall between two reads;
 * the verdict does not depend on how fast the machine is, and a failure of the run reaches the test. The
 * first train seen stops the run.
 *
 * @since Goal 10 dispatcher-cannot-approve-trains fix
 */
@DisplayName("ExampleRegistry perception-port DI wiring — Goal 10 dispatcher-cannot-approve-trains fix")
class ExampleRegistryPerceptionPortWiringTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	@DisplayName(
		"createShuntingLoopExample's Koin-scoped NetworkPerceptionPort reports live train " +
			"positions during a real run, not a permanently-empty snapshot"
	)
	fun shuntingLoopExampleWiresSharedPerceptionPort() {
		val registry = get<ExampleRegistry>()
		val context = createExampleContext(registry, get(), "createShuntingLoopExample", "shuntingLoop", "300").tracked()
		// Resolve the SAME NetworkPerceptionPort instance the dispatcher agent's tools read
		// from, via Koin — not the port ExampleRegistry passes to AgentLoopDriver. Before the
		// fix these were two different instances; only this call proves they're unified now.
		val perceptionPort = context.scope.get<NetworkPerceptionPort>()

		var sawTrain = false
		val watching =
			object : SimulationController by NoOpSimulationController {
				override fun throttle(simDeltaSeconds: Double) {
					if (!sawTrain && perceptionPort.snapshot().trainPositions.isNotEmpty()) {
						sawTrain = true
						context.stop()
					}
				}
			}

		context.runWithItsDispatcher(watching)

		assertThat(sawTrain, name = "a snapshot with train positions during the run").isTrue()
	}
}
