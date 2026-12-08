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

import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.translate.forTrainWillPass
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.TrainHoldEvaluator
import cz.vutbr.fit.interlockSim.sim.onRunEnded
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * The production [TrainLifecyclePort] (command-model ADR part 2 §2.5): it keeps the hold table, puts each held
 * train's hold signal to STOP through the actuator's `setSignalAspect` path, and ends the holds at the control
 * step ([evaluateHolds], called from `ShuntingLoop.iteration` as the loop's [TrainHoldEvaluator]).
 *
 * **Install (at the drain D).** A hold is refused `DROPPED_INVALID` when the train is not active, is already
 * held or has no signal left ahead, and a give-way hold also when its other train X can no longer pass the
 * point P at D: no route-table chain from X's live position to its exit passes P (the commit half of the
 * far-side rule; the translator refuses the same at O and N with `CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN`).
 * Otherwise the hold signal is put to STOP for the train, and for a give-way hold the latch "X has occupied a
 * block bounded by P" is set at once when X occupies such a block now.
 *
 * **Release (at each control step).**
 * - `AfterTrainClears(X, P)`: the latch is set from the block-entry events, and X clears P when the latch is set
 *   and X neither occupies nor holds a block bounded by P any more, or when X has exited.
 * - `AtSimTime(t)`: at the first evaluation at or after `t`, so the resolution is one control step.
 * - `OnRelease`: never by itself; only [releaseHold] ends it.
 * - A held train that exits leaves the table.
 *
 * **End.** The aspect the signal showed at install is never written back: the route may have been cancelled
 * or replaced during the hold. When the signal showed a proceed aspect at install, the end asks
 * [HoldWorld.reclearForRoute] to clear it from the route set now: only a reserved path of the train that
 * starts at the signal gives it an aspect, the one the route-setting rule gives that path, recorded as cleared
 * for the train. With no such path (the continuation was cancelled, even with approach blocks still reserved)
 * the signal stays at STOP and nothing is recorded (logged at WARN); a route set later clears it the normal way.
 * A signal that showed STOP at install is left at STOP: the hold took no proceed aspect away, and so is a signal
 * the train has passed during the hold.
 *
 * No new kDisco process, wait or scheduled event is added, and with an empty table [evaluateHolds]
 * reads and writes nothing, so a run with no hold is unchanged (#895). Not in this class yet: the check that
 * keeps a held signal from being cleared by another path (`ClearedSignalLedger`, #1484) and the hold-aware
 * path-wait horizon of the train (R24).
 *
 * **Bounds and limits.**
 * - Stranding: an `AfterTrainClears(X, P)` hold whose X never clears P ends only when X exits; an X that was
 *   queued at install and is never admitted never ends it. The #1485 idle-work trigger catches such a run
 *   only where it is wired: the optional run watchdog of the desktop `ExampleRegistry`; neither
 *   `wireSynchronousDispatcher` nor fast-sim has one.
 * - No ideal-stop check (ADR §2.5, B1): a moving train under a proceed aspect is held with no check that it
 *   can still stop before the signal; the STOP is set at once and `Train.boundaryGuard` stops the train
 *   where it is.
 * - A low-level `Hold(T, AfterTrainClears(T, P))` (replay and emergency paths reach the port without the
 *   translator) is refused `DROPPED_INVALID`: a train cannot give way to itself.
 *
 * The live state at D is the loop's published snapshot ([snapshotSource]): an inline arm drains right after
 * the publication, so that snapshot is D (ADR part 1 §2, P3).
 *
 * Simulation thread only.
 *
 * @since Issue #1483 (Goal 9B SP5.10)
 */
class DefaultTrainLifecyclePort internal constructor(
	private val world: HoldWorld,
	private val snapshotSource: () -> DispatchLoopSnapshot,
	private val routeTable: () -> RouteTable,
	runs: SimulationEnvironment? = null
) : TrainLifecyclePort,
	TrainHoldEvaluator {
	/**
	 * The port of [loop] over [env]: the loop's approved trains and its published snapshot, and [actuator] for
	 * the signal writes. Its hold state is per run of [env] ([forgetRun] at every `RunEnded`).
	 *
	 * @param routeTable the #1471 route table of the far-side rule; empty until a producer builds it
	 */
	constructor(
		env: SimulationEnvironment,
		loop: ShuntingLoop,
		routeTable: () -> RouteTable = { RouteTable.EMPTY },
		actuator: NetworkActuatorPort = DefaultNetworkActuatorPort(env)
	) : this(EnvHoldWorld(env, loop::getApprovedTrains, actuator), loop::latestDispatchLoopSnapshot, routeTable, env)

	init {
		// Per run, like the routing run and the command-stream capture: a GUI Stop and Start runs the same context
		// and loop again. Registered at wiring, before the first run(), so it is delivered at every run's end.
		runs?.onRunEnded { forgetRun() }
	}

	private class Hold(
		val release: HoldRelease,
		val signal: String,
		val proceedAtInstall: Boolean
	) {
		var latched: Boolean = false
		var forTrainSeen: Boolean = false
	}

	/** The hold table, in install order. */
	private val holds = LinkedHashMap<String, Hold>()

	private var watching = false

	/** Whether [trainId] is held now. */
	fun isHeld(trainId: String): Boolean = trainId in holds

	override fun hold(
		trainId: String,
		release: HoldRelease
	): HoldOutcome {
		val refusal =
			when {
				trainId in holds -> "Train '$trainId' is already held"
				release is HoldRelease.AfterTrainClears && release.trainId == trainId ->
					"Train '$trainId' cannot be held until it clears '${release.clearOfName}' itself"
				!world.isActive(trainId) -> "Train '$trainId' is not an active train; nothing to hold"
				release is HoldRelease.AfterTrainClears && !forTrainWillPass(snapshotSource(), routeTable(), release) ->
					"Train '${release.trainId}' can no longer pass '${release.clearOfName}'; the hold would never end"
				else -> null
			}
		if (refusal != null) return dropped(refusal)
		val signal = world.holdSignalOf(trainId) ?: return dropped("Train '$trainId' has no signal left ahead")
		val proceedAtInstall = world.aspectOf(signal)?.isAllowing() == true
		if (!world.setAspect(signal, Signal.STOP, trainId)) return dropped("Signal '$signal' cannot show STOP")
		val entry = Hold(release, signal, proceedAtInstall)
		if (release is HoldRelease.AfterTrainClears) {
			watchOccupations()
			entry.forTrainSeen = world.isActive(release.trainId)
			entry.latched = world.occupiesBlockBoundedBy(release.trainId, release.clearOfName)
		}
		holds[trainId] = entry
		return HoldOutcome.Accepted
	}

	override fun releaseHold(trainId: String): HoldOutcome {
		if (trainId !in holds) {
			// No dedicated code (the run JSON schema stays 22): NO_ROUTE_HELD, with a message that says what is missing.
			return HoldOutcome.Refused(
				Denial.Plain(DenialCode.NO_ROUTE_HELD, "Train '$trainId' is not held; there is no hold to release")
			)
		}
		end(trainId)
		return HoldOutcome.Accepted
	}

	override fun evaluateHolds() {
		if (holds.isEmpty()) return
		// A plain loop: isDue updates the hold's latch and its forTrainSeen flag, so the side effect stays visible.
		val due = mutableListOf<String>()
		for ((train, hold) in holds) {
			if (!world.isActive(train) || isDue(hold)) due += train
		}
		due.forEach(::end)
	}

	override fun hasHeldTrainWithoutRoute(): Boolean =
		holds.isNotEmpty() && holds.keys.any { world.isActive(it) && !world.hasRouteAhead(it) }

	/** Whether [hold] ends now; for a give-way hold it first updates the hold's latch and its forTrainSeen flag. */
	private fun isDue(hold: Hold): Boolean =
		when (val release = hold.release) {
			is HoldRelease.AtSimTime -> world.simTime() >= release.simTime
			HoldRelease.OnRelease -> false
			is HoldRelease.AfterTrainClears -> {
				val forTrain = release.trainId
				val active = world.isActive(forTrain)
				if (active && world.occupiesBlockBoundedBy(forTrain, release.clearOfName)) hold.latched = true
				val exited = hold.forTrainSeen && !active
				hold.forTrainSeen = hold.forTrainSeen || active
				exited || (hold.latched && !world.holdsBlockBoundedBy(forTrain, release.clearOfName))
			}
		}

	/**
	 * Ends the hold of [trainId]. The aspect is derived from the route set now ([HoldWorld.reclearForRoute]),
	 * never restored from install: a cancelled continuation leaves the signal at STOP, a replacement route
	 * gets its own aspect.
	 *
	 * Only while the signal is still the train's hold signal ([HoldWorld.holdSignalOf], the same read that chose
	 * it at install: the last signal of the train's path to its next semaphore). A train that has passed it is
	 * bound to a signal beyond it, and its own path from the signal can still be reserved (it occupies the blocks
	 * beyond), so re-clearing would put a proceed aspect behind its head, which an opposing movement could read.
	 * Such a signal is left as it is and nothing is recorded. A signal the train is still bound to that cannot be
	 * cleared again is logged at WARN: it stays at STOP until the route expires or the #1485 trigger ends the run.
	 */
	private fun end(trainId: String) {
		val hold = holds.remove(trainId) ?: return
		if (!hold.proceedAtInstall || !world.isActive(trainId)) return
		if (world.holdSignalOf(trainId) != hold.signal) return
		if (!world.reclearForRoute(trainId, hold.signal)) {
			logger.warn {
				"The hold of train '$trainId' ended, but signal '${hold.signal}' stays at STOP: no reserved route of " +
					"the train starts at it any more"
			}
		}
	}

	/**
	 * Forgets the ended run's holds and drops the latch subscription (Issue #1483), on the simulation thread at
	 * `RunEnded`: a hold never outlives its run, and the next run's first give-way hold subscribes afresh, so no
	 * listener accumulates. No signal is touched: the run is over, and its signals are not this port's to clear.
	 */
	internal fun forgetRun() {
		holds.clear()
		if (watching) {
			world.stopWatchingOccupations()
			watching = false
		}
	}

	/** Subscribes the latch to the block-entry events, once per run, on its first give-way hold. */
	private fun watchOccupations() {
		if (watching) return
		watching = true
		world.watchOccupations { train, boundaryNames ->
			holds.values.forEach { hold ->
				val release = hold.release
				if (release is HoldRelease.AfterTrainClears &&
					release.trainId == train &&
					release.clearOfName in boundaryNames
				) {
					hold.latched = true
				}
			}
		}
	}

	private fun dropped(detail: String): HoldOutcome =
		HoldOutcome.Refused(Denial.Plain(DenialCode.DROPPED_INVALID, detail))
}
