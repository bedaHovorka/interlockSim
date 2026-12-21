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
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.ArmCommandExecution
import cz.vutbr.fit.interlockSim.command.ArmLoopHooks
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.armCommandExecution
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleMessageRenderer
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Test

/**
 * An LLM emergency cancel that is committed or refused at its drain D reaches the next cycle message as one outcome
 * line headed by the call (Issue #1728; ADR part 2 §2.3 and §2.6): the refusal with its code when the kernel refused
 * it (an E-row of §2.6), what was done when it was carried out. The wiring is the routed LLM arm's: a real
 * [DispatchDecisionApplier] over a real emergency queue and a live route.
 */
class EmergencyOutcomeLineTest : DispatcherKoinTestBase() {
	private val channel = AppliedOutcomeChannel()
	private lateinit var context: DefaultSimulationContext
	private lateinit var execution: ArmCommandExecution
	private lateinit var pipeline: RoutedPipeline
	private lateinit var applier: DispatchDecisionApplier

	private fun wire(mode: DispatcherMode? = null) {
		context = TestFixtures.newShuntingSimulationContext().tracked()
		val loop = ShuntingLoop(context, END_TIME)
		val actuator = DefaultNetworkActuatorPort(env = context)
		execution =
			armCommandExecution(
				env = context,
				routeTable = RouteTable.EMPTY,
				actuator = actuator,
				loop =
					ArmLoopHooks(
						admitTrain = loop::approveQueuedTrain,
						approvedTrains = loop::getApprovedTrains,
						snapshotSource = loop::latestDispatchLoopSnapshot,
						installHoldEvaluator = { loop.holdEvaluator = it }
					),
				idleWatchdogStepArmed = true
			)
		pipeline = RoutedPipeline(snapshotSource = loop::latestDispatchLoopSnapshot, routeTable = RouteTable.EMPTY)
		applier =
			DispatchDecisionApplier(
				queue = DirectDecisionHandOff(),
				networkActuator = actuator,
				onApproveTrain = loop::approveQueuedTrain,
				commandExecution = execution,
				outcomeSink = channel,
				snapshotSource = loop::latestDispatchLoopSnapshot,
				routed = pipeline,
				correlationMap = CommandCorrelationMap(),
				routeTable = RouteTable.EMPTY,
				modeState = mode?.let { override -> DispatcherModeState().also { it.setOverride(override) } }
			)
	}

	/** A live, not entered route of a train that never exists: its id as the model names it. */
	private fun liveRouteId(): String {
		val inOuts = context.getInOuts()
		val planted =
			context.getRoutingServices().getPathReservationService().reservePath(
				"Phantom",
				context.toDynamic(inOuts.single { it.name == "A" }),
				context.toDynamic(inOuts.single { it.name == "B" })
			)
		assertThat(planted).isInstanceOf(PathReservationService.ReservationResult.Success::class)
		return "R${(planted as PathReservationService.ReservationResult.Success).routeId}"
	}

	private fun nextCycleMessage(): String =
		CycleMessageRenderer(outcomeFeed = channel).render(
			DispatchObservation(
				snapshot = cz.vutbr.fit.interlockSim.ports.SimulationSnapshot.EMPTY,
				unapprovedTrains = emptyList(),
				innerBlockInputs = emptyList(),
				outerBlockInputs = emptyList()
			),
			null
		)

	@Test
	fun `an emergency cancel refused at the drain shows its refusal line in the next cycle message`() {
		wire()
		execution.emergencyQueue.post(LowLevelCommand.EmergencyCancel(FREED_ROUTE, ActionAuthor.LLM, 0L))

		applier.onControlStep()

		assertThat(nextCycleMessage()).contains(
			"cancel_route($FREED_ROUTE, emergency): REFUSED (DROPPED_INVALID, NEVER) — Route $FREED_ROUTE is not live"
		)
	}

	@Test
	fun `an emergency cancel carried out at the drain shows its applied line in the next cycle message`() {
		wire()
		val routeId = liveRouteId()
		execution.emergencyQueue.post(LowLevelCommand.EmergencyCancel(routeId, ActionAuthor.LLM, 0L))

		applier.onControlStep()

		val message = nextCycleMessage()
		assertThat(message).contains("cancel_route($routeId, emergency): ")
		// The planted route is not entered, but its blocks are approach-locked: the signal is at STOP, the blocks stay.
		assertThat(message).contains("signal at STOP; route deferred (blocks kept).")
		assertThat(message).doesNotContain("REFUSED")
	}

	@Test
	fun `the emergency outcome's id numbers from the run's hand-off counter`() {
		wire()
		val before = pipeline.handOff.nextId().value
		val routeId = liveRouteId()
		execution.emergencyQueue.post(LowLevelCommand.EmergencyCancel(routeId, ActionAuthor.LLM, 0L))

		applier.onControlStep()

		val outcomes = channel.drainSince(0L).filterIsInstance<AppliedOutcome.CommandOutcome>()
		val emergency = outcomes.single()
		assertThat(emergency.id.value, name = "the minted id of the line").isEqualTo(before + 1)
		assertThat(pipeline.handOff.nextId().value, name = "the counter after the mint").isEqualTo(before + 2)
	}

	@Test
	fun `an emergency cancel the dispatcher mode gate drops publishes no outcome line`() {
		wire(DispatcherMode.MANUAL)
		execution.emergencyQueue.post(LowLevelCommand.EmergencyCancel(FREED_ROUTE, ActionAuthor.LLM, 0L))

		applier.onControlStep()

		assertThat(nextCycleMessage(), name = "no line for a dropped cancel").doesNotContain("cancel_route(")
		assertThat(channel.drainSince(0L), name = "the channel holds nothing published").isEmpty()
	}

	private companion object {
		const val END_TIME = 60L
		const val FREED_ROUTE = "R99"
	}
}
