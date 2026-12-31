/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.NetworkCommandExecutor
import cz.vutbr.fit.interlockSim.command.translate.TranslatorFixtures
import cz.vutbr.fit.interlockSim.context.navigation.HeldSignalMarks
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationServiceTestBase
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.admitting
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import org.junit.jupiter.api.BeforeEach

/**
 * The live emergency channel of the #1484 tests on `vyhybna.xml` (main line `A - zA - vA - doA1 - doB1 - vB - zB -
 * B`): the executor's emergency path over the context's route records, signals and held-signal marks, and a hold port
 * on the same railway. Only two reads of the train `T1` are stubbed, as in the hold tests: it is active, and its
 * next signal ahead is [signalAhead] (`null`: none left). [now] is the hold world's clock.
 */
abstract class EmergencyChannelFixture : PathReservationServiceTestBase() {
	protected var signalAhead: String? = "zA"
	protected var now: Double = 0.0
	protected lateinit var actuator: DefaultNetworkActuatorPort
	protected lateinit var holdPort: DefaultTrainLifecyclePort
	protected lateinit var executor: NetworkCommandExecutor
	protected lateinit var marks: HeldSignalMarks

	@BeforeEach
	fun buildChannel() {
		actuator = DefaultNetworkActuatorPort(environment)
		val envWorld = EnvHoldWorld(environment, { emptyList() }, actuator)
		val world =
			object : HoldWorld by envWorld {
				override fun isActive(train: String): Boolean = train == TRAIN

				override fun holdSignalOf(train: String): String? = signalAhead.takeIf { train == TRAIN }

				override fun simTime(): Double = now
			}
		holdPort = DefaultTrainLifecyclePort(world, { TranslatorFixtures.snapshot() }, { TranslatorFixtures.routeTable })
		executor =
			NetworkCommandExecutor(
				actuator,
				admitTrain = admitting(),
				trainLifecyclePort = holdPort,
				emergencyWorld = EnvEmergencyWorld(simulationContext, world)
			)
		marks = simulationContext.getRoutingServices().getHeldSignalMarks()
	}

	/** Reserves `from -> to` for [TRAIN] and returns its route id and blocks. */
	protected fun route(
		from: String,
		to: String
	): Pair<String, List<DynamicTrackBlock>> {
		val result = assertReservationSuccess(service.reservePath(TRAIN, separator(from), separator(to)))
		return "R${checkNotNull(result.routeId)}" to result.reservedBlocks
	}

	private fun separator(name: String): DynamicPathSeparator =
		if (name.length == 1) inOutNamed(name) else findSemaphoreByName(name)

	/** [TRAIN] stands on [block]: the route that holds it is entered. */
	protected fun stand(block: DynamicTrackBlock) {
		block.enter(FakeTrackOccupant(TRAIN))
	}

	protected fun emergencyCancel(
		routeId: String,
		author: ActionAuthor = ActionAuthor.LLM
	): CommitResult = executor.executeEmergency(LowLevelCommand.EmergencyCancel(routeId, author, 0L), drainTick = 1L)

	protected fun emergencyHold(): CommitResult =
		executor.executeEmergency(LowLevelCommand.EmergencyHold(TRAIN, ActionAuthor.EMERGENCY_SYSTEM, 0L), drainTick = 1L)

	protected fun signal(name: String): DynamicRailSemaphore = findSemaphoreByName(name)

	protected fun ownedByTrain(blocks: List<DynamicTrackBlock>): Boolean = blocks.all { registry.getOwner(it) == TRAIN }

	protected companion object {
		const val TRAIN = "T1"
	}
}
