/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.ArmLoopHooks
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.armCommandExecution
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.planner.RefusalPoint
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * What a V1 route command the translator refuses for a train that has not entered (Issue #1657) reports on the
 * inline applier, per the ruling of the #1584a / #1657 fork: the dispatcher's observation channel gets an
 * [AppliedOutcome.DroppedInvalid] carrying the denial's detail, and the action outcome is the typed
 * `ORIGIN_NOT_AT_TRAIN_POSITION` denial refused at [RefusalPoint.TRANSLATION], with the command's author.
 * [InlineV1TranslationRefusalTest] pins the run figures of the same refusal; this pins what the model sees.
 *
 * `shuntingLoop` (`vyhybna.xml`) with its route table: the first generated train waits queued at its entry InOut,
 * and `zB` is a station signal.
 */
@Tag("integration-test")
class InlineV1RefusalOutcomeTest : DispatcherKoinTestBase() {
	@Test
	fun `a refused ReservePath and RequestRoute publish DroppedInvalid and a TRANSLATION denial`() {
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, END_TIME)
		val perception = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains)
		loop.snapshotCaptureHook = perception::captureSnapshot
		val routeTable = buildRouteTable(context)
		val actuator = DefaultNetworkActuatorPort(env = context)
		val outcomeChannel = AppliedOutcomeChannel()
		val outcomes = mutableListOf<ActionOutcome>()
		val applier =
			DispatchDecisionApplier(
				queue = DirectDecisionHandOff(),
				networkActuator = actuator,
				onApproveTrain = loop::approveQueuedTrain,
				commandExecution =
					armCommandExecution(
						env = context,
						routeTable = routeTable,
						actuator = actuator,
						loop =
							ArmLoopHooks(
								admitTrain = loop::approveQueuedTrain,
								approvedTrains = loop::getApprovedTrains,
								snapshotSource = loop::latestDispatchLoopSnapshot,
								installHoldEvaluator = { loop.holdEvaluator = it }
							),
						idleWatchdogStepArmed = true
					),
				outcomeSink = outcomeChannel,
				actionOutcomeSink = ActionOutcomeSink { outcomes += it },
				snapshotSource = loop::latestDispatchLoopSnapshot,
				routeTable = routeTable
			)
		var train: String? = null
		var tick = 0L
		loop.controlStepListener =
			ControlStepListener {
				tick++
				val queued =
					loop
						.latestDispatchLoopSnapshot()
						.queuedTrains
						.firstOrNull()
						?.trainId
				if (train == null && queued != null) {
					train = queued
					applier.applyCommands(
						listOf(
							HighLevelCommand.ReservePath(queued, "zB", "doA1"),
							HighLevelCommand.RequestRoute(queued, "zB", "doA1")
						),
						ActionAuthor.LLM,
						REASON,
						tick
					)
				}
			}
		context.setMainProcess(loop)
		context.run()

		val refused = checkNotNull(train) { "no train was queued before the run ended" }
		val published = outcomeChannel.drainSince(0L)
		assertThat(published.size, name = "published outcomes: $published").isEqualTo(2)
		published.forEach { outcome ->
			assertThat(outcome).isInstanceOf<AppliedOutcome.DroppedInvalid>()
			val dropped = outcome as AppliedOutcome.DroppedInvalid
			assertThat(dropped.trainId).isEqualTo(refused)
			assertThat(dropped.message).contains("has not entered the network")
		}
		assertThat(outcomes.size, name = "action outcomes: $outcomes").isEqualTo(2)
		outcomes.forEach { outcome ->
			assertThat(outcome.denial?.code).isEqualTo(DenialCode.ORIGIN_NOT_AT_TRAIN_POSITION)
			assertThat(outcome.refusedAt).isEqualTo(RefusalPoint.TRANSLATION)
			assertThat(outcome.authored.author).isNotNull().isEqualTo(ActionAuthor.LLM)
			assertThat(outcome.authored.reason).isEqualTo(REASON)
		}
	}

	private companion object {
		const val END_TIME = 20L
		const val REASON = "pre-set a route from a station signal"
	}
}
