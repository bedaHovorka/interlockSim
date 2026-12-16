/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEmpty
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.dispatcher.CorrelationCycleCounter
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.DefaultDispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPositionReading
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.inOutCandidate
import cz.vutbr.fit.interlockSim.testutil.semaphoreCandidates
import io.mockk.coEvery
import io.mockk.confirmVerified
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * Issue #1413: a timed-out LLM cycle driven by [AgentLoopDriver] is silent. Until #1413 the rule
 * fallback posted a request after it, decided on the latest published state (Issue #1343, which
 * this test pinned before); now nothing is posted, and the train waits for a later cycle.
 *
 * The [NetworkPerceptionPort] is a strict mock with no answers at all: any read or sim-thread
 * capture request would throw, and [confirmVerified] proves none was made on the whole cycle (C3).
 */
@DisplayName("AgentLoopDriver: a timed-out LLM cycle posts nothing (no rule fallback, #1413)")
class AgentLoopDriverSilentCycleTest {
	private val train = "Train #4"

	private val trainOnKb =
		BlockInputObservation(
			blockId = "kB",
			towardSemaphoreName = "zB",
			state = TrackFacility.State.OCCUPIED,
			ownerTrainId = train,
			isApproachingThisInput = true,
			pathSetUpTowardThisInput = false,
			pathAlreadyExtendedBeyond = false,
			candidateTargets = semaphoreCandidates("doA1")
		)

	private val trainOnK1 =
		trainOnKb.copy(
			blockId = "k1",
			towardSemaphoreName = "doA1",
			candidateTargets = listOf(inOutCandidate("A", available = true))
		)

	private val kbFree =
		trainOnKb.copy(
			state = TrackFacility.State.FREE,
			ownerTrainId = null,
			isApproachingThisInput = false,
			candidateTargets = emptyList()
		)

	private fun snapshotAt(simTime: Double): SimulationSnapshot =
		SimulationSnapshot.EMPTY.copy(
			simTime = simTime,
			trainPositions = listOf(TrainPositionReading(train, 5.0, 0.0, 0.0, null))
		)

	@Volatile
	private var publishedTick: ShuntingLoop.TickObservation =
		ShuntingLoop.TickObservation(emptyList(), emptyList(), listOf(trainOnKb), tick = 1L, snapshot = snapshotAt(100.0))

	private val perceptionPort = mockk<NetworkPerceptionPort>()

	private fun adapter(koogAgent: KoogDispatchAgent): KoogAgentPlanAdapter {
		val agentFactory = mockk<KoogAgentFactory>()
		coEvery { agentFactory.createAgent(any()) } returns koogAgent
		return KoogAgentPlanAdapter(
			agentFactory = agentFactory,
			context = mockk<DefaultSimulationContext>(),
			inferenceTimeout = Duration.ofMillis(50),
			correlationCycles = CorrelationCycleCounter(),
			sinkHolder = SinkHolder()
		)
	}

	private fun driver(
		koogAdapter: KoogAgentPlanAdapter,
		commandQueue: DirectDecisionHandOff = DirectDecisionHandOff()
	): AgentLoopDriver =
		AgentLoopDriver(
			perceptionPort = perceptionPort,
			planner = koogAdapter,
			commandQueue = commandQueue,
			controller = mockk<SimulationController>(relaxed = true),
			dispatchLoopSensorPort = DefaultDispatchLoopSensorPort { publishedTick },
			plannerTickSource = koogAdapter
		)

	@Test
	@DisplayName("a timed-out cycle posts nothing, with no capture")
	fun timedOutCyclePostsNothing() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			// The simulation keeps running during the inference: Train #4 moves from kB onto k1.
			publishedTick =
				ShuntingLoop.TickObservation(
					emptyList(),
					listOf(trainOnK1),
					listOf(kbFree),
					tick = 16L,
					snapshot = snapshotAt(130.0)
				)
			delay(500)
			emptyList()
		}
		val commandQueue = DirectDecisionHandOff()

		runBlocking { driver(adapter(koogAgent), commandQueue).runCycle() }

		assertThat(commandQueue.drain()).isEmpty()
		confirmVerified(perceptionPort)
	}
}
