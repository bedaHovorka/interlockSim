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

import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.navigation.ExpiryClocks
import cz.vutbr.fit.interlockSim.context.navigation.HeldSignalMarks
import cz.vutbr.fit.interlockSim.context.navigation.PathResult
import cz.vutbr.fit.interlockSim.context.navigation.clearSemaphoreForRoute
import cz.vutbr.fit.interlockSim.context.navigation.extractUniqueBlocks
import cz.vutbr.fit.interlockSim.context.rethrowProcessControl
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection
import cz.vutbr.fit.interlockSim.sim.Train
import cz.vutbr.fit.interlockSim.sim.events.BlockEvent
import cz.vutbr.fit.interlockSim.sim.events.BlockEventListener
import cz.vutbr.fit.interlockSim.sim.separatorName
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * What [DefaultTrainLifecyclePort] reads and writes of the live railway, on the simulation thread. A point is
 * named by its separator name (signal, switch or InOut); a block is bounded by a point when the point is one of
 * its two ends.
 *
 * @since Issue #1483 (Goal 9B SP5.10)
 */
internal interface HoldWorld {
	/** The simulated time now, in seconds. */
	fun simTime(): Double

	/** Whether [train] is approved and has not exited. */
	fun isActive(train: String): Boolean

	/** The hold signal of [train]: the signal it stands at or the next one ahead; `null` when there is none. */
	fun holdSignalOf(train: String): String?

	/** The aspect [signal] shows, or `null` for an unknown name. */
	fun aspectOf(signal: String): Signal?

	/** Sets [signal] to [aspect] on behalf of [train]; `false` when the signal cannot show it. */
	fun setAspect(
		signal: String,
		aspect: Signal,
		train: String
	): Boolean

	/** Whether [train] physically occupies a block bounded by [point]. */
	fun occupiesBlockBoundedBy(
		train: String,
		point: String
	): Boolean

	/** Whether [train] occupies or holds (reserves) a block bounded by [point]. */
	fun holdsBlockBoundedBy(
		train: String,
		point: String
	): Boolean

	/** Whether [train] holds a reserved block it does not occupy yet: its route ahead is set. */
	fun hasRouteAhead(train: String): Boolean

	/**
	 * Clears [signal] again for [train] at the end of a hold, by the route-setting rule and from the route set
	 * NOW: only when [train] holds a reserved path that starts at [signal] (`findReservedPathForTrain`) and the
	 * signal faces that path's first block, it gets the aspect the one route-setting rule of
	 * [RouteSignalConfigurator] gives that block (`clearSemaphoreForRoute`, Issue #1578: `configureSemaphoreSignal`,
	 * failing closed) and is recorded as cleared for [train]. Otherwise it is left as it is (STOP) and nothing is recorded: an approach block still reserved
	 * is not a route through [signal]. Such a signal stays at STOP until the route expires or the #1485 idle-work
	 * trigger ends the run; the caller logs it.
	 *
	 * A train that has passed [signal] can still hold such a path (it occupies the blocks beyond), so this must
	 * be asked only while [signal] is still ahead of the train: the caller checks [holdSignalOf] first.
	 *
	 * The aspect is a new clearing of the signal by the one rule route setting uses (`clearSemaphoreForRoute`,
	 * Issue #1578), never the aspect it showed before the hold. That rule's strict facing lookup can fail (a first
	 * block that does not bound [signal]); this runs on the simulation thread, so it then fails closed: [signal]
	 * stays at STOP, a WARN is logged and the result is `false`, the run goes on.
	 *
	 * @return whether [signal] shows a proceed aspect for [train] afterwards
	 */
	fun reclearForRoute(
		train: String,
		signal: String
	): Boolean

	/**
	 * Marks [signal] as the signal of a live hold (Issue #1484, `HeldSignalMarks`): no proceed writer may clear it
	 * until [unmarkHeld].
	 */
	fun markHeld(signal: String)

	/** Ends the mark of [signal] and forgets a clearing route setting withheld from it. */
	fun unmarkHeld(signal: String)

	/** Whether route setting withheld a proceed aspect from [signal] while it was marked (Issue #1484). */
	fun proceedSuppressed(signal: String): Boolean

	/**
	 * Whether the emergency channel latched [signal] at STOP (Issue #1484 row (b), ruling E7): [reclearForRoute]
	 * does not clear it then; the caller reads it to say why the signal stays at STOP.
	 */
	fun isEmergencyStopped(signal: String): Boolean

	/** Stops the expiry clocks of [train]'s holding (Issue #1484, `ExpiryClocks`). */
	fun freezeClocks(train: String)

	/** Restarts the expiry clocks of [train]'s holding from now: the end of its hold. */
	fun thawClocks(train: String)

	/**
	 * Forgets every frozen clock and every floor of the context's expiry clocks, at the end of a run: simulated time
	 * restarts at 0 in the next run of the context, so a floor of this run would hold back the clocks of a train
	 * of the same name there (Issue #1484).
	 */
	fun clearClocks()

	/**
	 * Subscribes [onOccupied] to every entry of a train into a block: the entering train and the names of the block's
	 * ends. Called at most once per run of a port, on its first give-way hold, so a run with no such hold subscribes
	 * nothing.
	 */
	fun watchOccupations(onOccupied: (train: String, boundaryNames: Set<String>) -> Unit)

	/** Drops the subscription of [watchOccupations], at the end of a run; nothing when there is none. */
	fun stopWatchingOccupations()
}

/**
 * The [HoldWorld] of a running simulation: [env]'s blocks and signals, the trains of [activeTrains], and
 * [actuator]'s `setSignalAspect` for every aspect write.
 *
 * @since Issue #1483 (Goal 9B SP5.10)
 */
internal class EnvHoldWorld(
	private val env: SimulationEnvironment,
	private val activeTrains: () -> List<Train>,
	private val actuator: NetworkActuatorPort
) : HoldWorld {
	/** Every block, read once on first use: blocks are not added or removed at run time. */
	private val blocksByEnd: Map<String, List<DynamicTrackBlock>> by lazy {
		val byEnd = linkedMapOf<String, MutableList<DynamicTrackBlock>>()
		env.getGraph().values().filterIsInstance<DynamicTrackBlock>().forEach { block ->
			block
				.ends()
				.mapNotNull(::separatorName)
				.distinct()
				.forEach { byEnd.getOrPut(it) { mutableListOf() } += block }
		}
		byEnd
	}

	private val allBlocks: List<DynamicTrackBlock> by lazy {
		env
			.getGraph()
			.values()
			.filterIsInstance<DynamicTrackBlock>()
			.toList()
	}

	private val signalsByName: Map<String, DynamicRailSemaphore> by lazy {
		blocksByEnd.values
			.flatten()
			.flatMap { it.ends().toList() }
			.filterIsInstance<DynamicRailSemaphore>()
			.filter { it.name.isNotBlank() }
			.associateBy { it.name }
	}

	/** The context's held-signal marks and expiry clocks (Issue #1484), read once. */
	private val heldSignalMarks: HeldSignalMarks by lazy { env.getRoutingServices().getHeldSignalMarks() }

	private val expiryClocks: ExpiryClocks by lazy { env.getRoutingServices().getExpiryClocks() }

	/** The latch subscription of the current run, or `null` (per run: [stopWatchingOccupations] drops it). */
	private var occupationListener: BlockEventListener? = null

	private fun train(name: String): Train? = activeTrains().firstOrNull { it.name == name && !it.terminated() }

	override fun simTime(): Double = currentSimulationTime()

	override fun isActive(train: String): Boolean = train(train) != null

	override fun holdSignalOf(train: String): String? =
		(train(train)?.nextSemaphore() as? DynamicRailSemaphore)?.let(::separatorName)

	override fun aspectOf(signal: String): Signal? = signalsByName[signal]?.signal

	override fun setAspect(
		signal: String,
		aspect: Signal,
		train: String
	): Boolean = actuator.setSignalAspect(signal, aspect, train)

	private fun DynamicTrackBlock.occupiedBy(train: String): Boolean =
		getState() == TrackFacility.State.OCCUPIED && (occupant?.name ?: trainName) == train

	override fun occupiesBlockBoundedBy(
		train: String,
		point: String
	): Boolean = blocksByEnd[point].orEmpty().any { it.occupiedBy(train) }

	override fun holdsBlockBoundedBy(
		train: String,
		point: String
	): Boolean = blocksByEnd[point].orEmpty().any { it.occupiedBy(train) || it.trainName == train }

	override fun hasRouteAhead(train: String): Boolean =
		allBlocks.any { it.getState() == TrackFacility.State.RESERVED && it.trainName == train }

	override fun markHeld(signal: String) {
		signalsByName[signal]?.let(heldSignalMarks::markHeldSignal)
	}

	override fun unmarkHeld(signal: String) {
		signalsByName[signal]?.let(heldSignalMarks::unmarkHeldSignal)
	}

	override fun proceedSuppressed(signal: String): Boolean =
		signalsByName[signal]?.let(heldSignalMarks::proceedSuppressedDuringHold) == true

	override fun isEmergencyStopped(signal: String): Boolean =
		signalsByName[signal]?.let(heldSignalMarks::isEmergencyStopped) == true

	override fun freezeClocks(train: String) = expiryClocks.freeze(train)

	override fun thawClocks(train: String) = expiryClocks.thaw(train, simTime())

	override fun clearClocks() = expiryClocks.clear()

	/**
	 * The route clearing rule of `RouteSignalConfigurator`, called, not composed: [clearSemaphoreForRoute] for the
	 * path's first block (the facing check and the aspect of [SimulationEnvironment.configureSemaphoreSignal], its
	 * speed limit from the block; Issue #1578), then the cleared-signal ledger entry: the actuator's
	 * attributed `setSignalAspect`, which records through `PathReservationService.recordExternalClearedSemaphore`
	 * into the same ledger the configurator writes. The path is the one the train itself would follow from the
	 * signal
	 * (`TrainNavigationService.findReservedPathForTrain`): every block of it reserved for the train, up to the
	 * next signal.
	 */
	override fun reclearForRoute(
		train: String,
		signal: String
	): Boolean {
		val semaphore = signalsByName[signal] ?: return false
		// Issue #1484 (rulings H1, E7): a signal still marked held or emergency-stopped is not cleared. The port
		// refuses a second hold on a signal that carries one, so the held half guards a mark it did not set.
		if (heldSignalMarks.isProceedWithheld(semaphore)) return false
		val navigation = env.getRoutingServices().getTrainNavigationService()
		val path = (navigation.findReservedPathForTrain(train, semaphore) as? PathResult.Available)?.path ?: return false
		val firstBlock = extractUniqueBlocks(path.filterIsInstance<TrackSection>()).firstOrNull() ?: return false
		if (!clearFailClosed(train, semaphore, firstBlock)) return false
		val aspect = semaphore.signal
		// The attributed write of the aspect just set changes nothing on the signal (its direction stays) and
		// records it as cleared for the train in the ledger.
		return aspect.isAllowing() && actuator.setSignalAspect(signal, aspect, train)
	}

	/**
	 * [clearSemaphoreForRoute], failing closed when its strict facing lookup cannot resolve: `false` and a WARN,
	 * [semaphore] left as it is (STOP), instead of an exception on the simulation thread (Issue #1578). kDisco's
	 * process control is never converted: a cancellation is [kotlin.coroutines.cancellation.CancellationException],
	 * an [IllegalStateException], so [rethrowProcessControl] runs first in every arm and the very instance leaves
	 * (Issue #1578 review).
	 */
	private fun clearFailClosed(
		train: String,
		semaphore: DynamicRailSemaphore,
		firstBlock: DynamicTrackBlock
	): Boolean {
		try {
			return clearSemaphoreForRoute(env, semaphore, firstBlock)
		} catch (e: SimulationException) {
			rethrowProcessControl(e)
			warnFailClosed(train, semaphore, e)
		} catch (e: IllegalStateException) {
			rethrowProcessControl(e)
			warnFailClosed(train, semaphore, e)
		} catch (e: IllegalArgumentException) {
			// No producer today ([requireSimulation] throws SimulationException, `check` a
			// IllegalStateException); kept to the contract's shape; the rethrow keeps the contract uniform.
			rethrowProcessControl(e)
			warnFailClosed(train, semaphore, e)
		}
		return false
	}

	private fun warnFailClosed(
		train: String,
		semaphore: DynamicRailSemaphore,
		failure: Exception
	) {
		logger.warn(failure) {
			"End of the hold of $train: signal ${semaphore.name} stays at STOP, the facing check of its " +
				"route-setting rule failed: ${failure.message}"
		}
	}

	/**
	 * Listens on [env]'s block-event bus ([SimulationEnvironment.addBlockEventListener]), where
	 * `Train.Front.separatorAction` fires [BlockEvent.OccupancySet] on every block entry, with or without a GUI.
	 * Not on [SimulationEnvironment.addBlockOccupancyListener]: that channel carries only reservations and
	 * releases (a [DynamicTrackBlock] has no event sink in a simulation context), and not on
	 * [SimulationEnvironment.onBlockEvent], which ignores a listener added after the run has started, while
	 * this subscription is made lazily, on the first give-way hold.
	 */
	override fun watchOccupations(onOccupied: (train: String, boundaryNames: Set<String>) -> Unit) {
		val listener =
			BlockEventListener { event ->
				if (event is BlockEvent.OccupancySet) {
					onOccupied(
						event.occupant.name,
						event.block
							.ends()
							.mapNotNull(::separatorName)
							.toSet()
					)
				}
			}
		occupationListener = listener
		env.addBlockEventListener(listener)
	}

	override fun stopWatchingOccupations() {
		occupationListener?.let(env::removeBlockEventListener)
		occupationListener = null
	}
}
