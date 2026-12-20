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
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.HeldSignalMarks
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.sim.collision.CollisionWarning
import cz.vutbr.fit.interlockSim.sim.collision.DefaultCollisionDetectionService
import cz.vutbr.fit.interlockSim.sim.separatorName
import cz.vutbr.fit.interlockSim.util.cellsByName
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * The [EmergencyWorld] of a running simulation (Issue #1484): the route records of [env]'s registry, the next signal
 * ahead of a train from [holdWorld] (the same read that picks a hold signal), the context's [HeldSignalMarks] for the
 * STOP latch, and [env]'s collision detection service for the Warnings entry.
 *
 * Simulation thread only.
 *
 * @since Issue #1484 (Goal 9B SP5.11)
 */
internal class EnvEmergencyWorld(
	private val env: SimulationContext,
	private val holdWorld: HoldWorld
) : EmergencyWorld {
	private val registry: PathReservationRegistry by lazy { env.scope.get<PathReservationRegistry>() }

	private val marks: HeldSignalMarks by lazy { env.getRoutingServices().getHeldSignalMarks() }

	/** Every named semaphore, and each InOut's entry signal under the InOut's name. */
	private val signalsByName: Map<String, DynamicRailSemaphore> by lazy {
		env.getRailWayNetGrid().cellsByName<DynamicRailSemaphore> { it.name }.filterKeys { it.isNotBlank() } +
			env.getInOuts().filter { it.name.isNotBlank() }.associate { it.name to it.inSemaphore }
	}

	override fun route(routeId: String): EmergencyRouteState? {
		val seq = RouteIds.parse(routeId) ?: return null
		val held = registry.heldRoute(seq) ?: return null
		return EmergencyRouteState(held.trainId, separatorName(held.from), held.entered)
	}

	override fun nextSignalOf(train: String): String? = holdWorld.holdSignalOf(train)

	override fun emergencyStop(
		signal: String,
		train: String,
		drainTick: Long
	): Boolean {
		val semaphore = signalsByName[signal] ?: return false
		marks.markEmergencyStopped(semaphore, drainTick)
		semaphore.signal = Signal.STOP
		val stopped = !semaphore.signal.isAllowing()
		logger.warn { "Emergency STOP at signal $signal for train $train" }
		return stopped
	}

	override fun liftEmergencyStop(
		startName: String,
		drainTick: Long
	): Boolean {
		val semaphore = signalsByName[startName] ?: return false
		if (!marks.isEmergencyStopped(semaphore)) return false
		if (marks.isEmergencyStopSetAt(semaphore, drainTick)) {
			logger.info {
				"The emergency STOP at signal $startName stays latched: it was set in drain $drainTick, so a route " +
					"command of the same drain cannot lift it"
			}
			return false
		}
		marks.liftEmergencyStop(semaphore)
		logger.info { "The emergency STOP at signal $startName is lifted: a dispatcher route is set from it" }
		return true
	}

	override fun relatchEmergencyStop(startName: String) {
		val semaphore = signalsByName[startName] ?: return
		marks.markEmergencyStopped(semaphore, HeldSignalMarks.UNSTAMPED)
		semaphore.signal = Signal.STOP
		logger.warn {
			"The emergency STOP at signal $startName stays latched: the dispatcher route set from it was not granted"
		}
	}

	override fun announce(
		train: String,
		signal: String,
		author: ActionAuthor?,
		what: String
	) {
		val warning = CollisionWarning.EmergencyAct(train, signal, author?.name, what, currentSimulationTime())
		logger.warn { warning.describe() }
		(env.getCollisionServices().getCollisionDetectionService() as? DefaultCollisionDetectionService)
			?.emitWarning(warning)
	}
}
