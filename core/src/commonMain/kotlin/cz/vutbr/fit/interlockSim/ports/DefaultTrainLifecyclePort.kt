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
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopCause
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.TrainHoldEvaluator
import cz.vutbr.fit.interlockSim.sim.onRunEnded
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * The detail of a `release_hold` of a train with no hold (`NO_ROUTE_HELD`, Issue #1639). It names no train: the
 * V2 outcome line echoes the call, and a refusal detail never repeats a call argument (ADR part 2 §2.3).
 */
const val NO_HOLD_TO_RELEASE: String = "no hold to release"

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
 * **Held signal and clocks (Issue #1484).** At install the hold signal is marked held in the context's
 * `ClearedSignalLedger` (`HeldSignalMarks`): no proceed writer clears it while the hold is live; route setting
 * through it is granted with the signal left at STOP, and that withheld clearing is noted. The train's expiry
 * clocks stand still (`ExpiryClocks.freeze`). At the end, on every branch (release, exit, a passed signal, the run
 * end), the mark goes first and the clocks restart from now.
 *
 * **End.** The aspect the signal showed at install is never written back: the route may have been cancelled
 * or replaced during the hold. When the signal showed a proceed aspect at install, or route setting withheld a
 * clearing from it during the hold, the end asks
 * [HoldWorld.reclearForRoute] to clear it from the route set now: only a reserved path of the train that
 * starts at the signal gives it an aspect, the one the route-setting rule gives that path, recorded as cleared
 * for the train. With no such path (the continuation was cancelled, even with approach blocks still reserved)
 * the signal stays at STOP and nothing is recorded (logged at WARN); a route set later clears it the normal way.
 * A signal that showed STOP at install and got no withheld clearing is left at STOP: the hold took no proceed
 * aspect away, and so is a signal the train has passed during the hold.
 *
 * No new kDisco process, wait or scheduled event is added, and with an empty table [evaluateHolds]
 * reads and writes nothing, so a run with no hold is unchanged (#895). The path-wait horizon of a held train is
 * hold-aware ([isHeld], [holdEndedAt], read by `Train.waitForPathOrReportStall`; Issue #1580, ruling R31).
 *
 * **Bounds and limits.**
 * - Stranding: an `AfterTrainClears(X, P)` hold whose X never clears P ends only when X exits; an X that was
 *   queued at install and is never admitted never ends it, and an `OnRelease` hold ends only by [releaseHold].
 *   The run is bounded all the same, by one idle clock per run (Issue #1580): an arm that wraps its control step
 *   in the #1485 idle-work step is bounded by that step (clause (c) of `ShuntingLoop.hasActionableWork` counts a
 *   held train with no route); every other arm has a [holdClock], fed at the end of [evaluateHolds], which ends
 *   the run with `DISPATCHER_IDLE` when the hold table stays non-empty for longer than its bound. No clock ends a
 *   hold or gives a proceed aspect: the bound ends the run and the train stays held.
 * - No ideal-stop check (ADR §2.5, B1): a moving train under a proceed aspect is held with no check that it
 *   can still stop before the signal; the STOP is set at once and `Train.boundaryGuard` stops the train
 *   where it is.
 * - A low-level `Hold(T, AfterTrainClears(T, P))` (replay and emergency paths reach the port without the
 *   translator) is refused `DROPPED_INVALID`: a train cannot give way to itself.
 *
 * The far-side check at D reads the state after the earlier commands of the same drain ([drainState]; ADR
 * part 1 P4, Issue #1581), not the snapshot the loop published before the drain: a route cancelled and freed, a
 * route set or a train admitted earlier in the drain counts. A route whose release was deferred by its approach
 * lock is still live, so it still counts as X's way. The production read is [LiveDrainState]: a private capture,
 * taken only for a give-way hold that passed the earlier checks, so a run with no such hold reads nothing more.
 *
 * Simulation thread only.
 *
 * @since Issue #1483 (Goal 9B SP5.10)
 */
class DefaultTrainLifecyclePort internal constructor(
	private val world: HoldWorld,
	private val drainState: () -> DispatchLoopSnapshot,
	private val routeTable: () -> RouteTable,
	private val runs: SimulationEnvironment? = null
) : TrainLifecyclePort,
	TrainHoldEvaluator {
	/**
	 * The port of [loop] over [env]: the loop's approved trains, the live state at the drain ([LiveDrainState])
	 * for the far-side check, and [actuator] for the signal writes. Its hold state is per run of [env]
	 * ([forgetRun] at every `RunEnded`).
	 *
	 * @param routeTable the #1471 route table of the far-side rule: the table built at wiring by
	 *   [cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable] on an arm that can hold, the empty table on a
	 *   rule-based arm (Issue #1588, owner ruling R44); no default hides the choice
	 */
	constructor(
		env: SimulationEnvironment,
		loop: ShuntingLoop,
		routeTable: () -> RouteTable,
		actuator: NetworkActuatorPort = DefaultNetworkActuatorPort(env)
	) : this(
		EnvHoldWorld(env, loop::getApprovedTrains, actuator),
		LiveDrainState(env, loop::getApprovedTrains, loop::latestDispatchLoopSnapshot),
		routeTable,
		env
	)

	init {
		// Per run, like the routing run and the command-stream capture: a GUI Stop and Start runs the same context
		// and loop again. Registered at wiring, before the first run(), so it is delivered at every run's end.
		runs?.onRunEnded { forgetRun() }
	}

	private class Hold(
		var release: HoldRelease,
		val signal: String,
		val proceedAtInstall: Boolean
	) {
		var latched: Boolean = false
		var forTrainSeen: Boolean = false
	}

	/** The hold table, in install order. */
	private val holds = LinkedHashMap<String, Hold>()

	private var watching = false

	/**
	 * The hold clock of this arm (Issue #1580): an [IdleWorkWatchdog] fed at the end of every [evaluateHolds]
	 * with `actionable` = the hold table is not empty, and no command noted into it. A table that stays non-empty
	 * for longer than its bound ends the run through [SimulationEnvironment.endRunByWatchdog] with
	 * [WatchdogStopCause.DISPATCHER_IDLE]; a step with an empty table clears it. `null` on an arm whose control
	 * step is wrapped in the idle-work step, which bounds the run instead (one idle clock per run). Installed by
	 * the arm's factory (`armCommandExecution`) before the first run. The feed reads and writes no kernel state.
	 */
	var holdClock: IdleWorkWatchdog? = null
		internal set

	/** The simulated time each train's latest hold of this run ended at (Issue #1580). */
	private val holdEnds = HashMap<String, Double>()

	/** Whether [trainId] is held now. */
	override fun isHeld(trainId: String): Boolean = trainId in holds

	override fun holdReleaseOf(trainId: String): HoldRelease? = holds[trainId]?.release

	override fun holdEndedAt(trainId: String): Double? = holdEnds[trainId]

	override fun hold(
		trainId: String,
		release: HoldRelease
	): HoldOutcome {
		val refusal =
			when {
				trainId in holds -> {
					"Train '$trainId' is already held"
				}

				release is HoldRelease.AfterTrainClears && release.trainId == trainId -> {
					"Train '$trainId' cannot be held until it clears '${release.clearOfName}' itself"
				}

				!world.isActive(trainId) -> {
					"Train '$trainId' is not an active train; nothing to hold"
				}

				release is HoldRelease.AfterTrainClears && !forTrainWillPass(drainState(), routeTable(), release) -> {
					"Train '${release.trainId}' can no longer pass '${release.clearOfName}'; the hold would never end"
				}

				else -> {
					null
				}
			}
		if (refusal != null) return dropped(refusal)
		val signal = world.holdSignalOf(trainId) ?: return dropped("Train '$trainId' has no signal left ahead")
		// The mark is per signal: a second live hold on it would be unmarked by the end of the first.
		holds.entries.firstOrNull { it.value.signal == signal }?.let { (holder, _) ->
			return dropped("Signal '$signal' already carries the hold of train '$holder'")
		}
		val proceedAtInstall = world.aspectOf(signal)?.isAllowing() == true
		if (!world.setAspect(signal, Signal.STOP, trainId)) return dropped("Signal '$signal' cannot show STOP")
		// Issue #1484 (rulings H1, C1): no proceed aspect on the hold signal and no expiry clock for the train while
		// the hold is live.
		world.markHeld(signal)
		world.freezeClocks(trainId)
		val entry = Hold(release, signal, proceedAtInstall)
		if (release is HoldRelease.AfterTrainClears) {
			watchOccupations()
			entry.forTrainSeen = world.isActive(release.trainId)
			entry.latched = world.occupiesBlockBoundedBy(release.trainId, release.clearOfName)
		}
		holds[trainId] = entry
		return HoldOutcome.Accepted
	}

	/**
	 * The emergency hold (Issue #1484, ruling E6): a held train's hold becomes `OnRelease`, keeping its signal, its
	 * proceed-at-install note, its withheld clearing and its frozen clocks, and is [HoldOutcome.Accepted]; a second
	 * emergency hold is accepted again and changes nothing. An unheld train is held as by [hold].
	 */
	override fun holdForEmergency(trainId: String): HoldOutcome {
		val held = holds[trainId] ?: return hold(trainId, HoldRelease.OnRelease)
		held.release = HoldRelease.OnRelease
		return HoldOutcome.Accepted
	}

	override fun releaseHold(trainId: String): HoldOutcome {
		if (trainId !in holds) {
			// No dedicated code: NO_ROUTE_HELD, with a message that says what is missing.
			return HoldOutcome.Refused(
				Denial.Plain(DenialCode.NO_ROUTE_HELD, NO_HOLD_TO_RELEASE)
			)
		}
		end(trainId)
		return HoldOutcome.Accepted
	}

	override fun evaluateHolds() {
		if (holds.isNotEmpty()) {
			// A plain loop: isDue updates the hold's latch and its forTrainSeen flag, so the side effect stays
			// visible.
			val due = mutableListOf<String>()
			for ((train, hold) in holds) {
				if (!world.isActive(train) || isDue(hold)) due += train
			}
			due.forEach(::end)
		}
		feedHoldClock()
	}

	/**
	 * Feeds the [holdClock] after the holds of this step are evaluated (Issue #1580). With no clock, nothing; with
	 * an empty table, the clock is cleared and nothing else happens.
	 *
	 * Open point (the flat hold clock, ruling R31): the clock is fed only "the table is non-empty", never a carried-out
	 * command, so it measures one continuous stretch of a non-empty table, whatever releases the holds in it: a hold
	 * with its own release (`AtSimTime`) that outlasts the bound ends the run like a hold that never ends, and holds
	 * on different trains that follow one another share one clock. The idle-work step of the arms that have one is
	 * narrower (it counts only a held train with no route and restarts at every applied command). Which shape the
	 * hold clock should have is the owner's ruling; the stall-horizon exemption of a held train covers the
	 * ownership-conflict horizon only.
	 */
	private fun feedHoldClock() {
		val clock = holdClock ?: return
		if (clock.atControlStep(world.simTime(), actionable = holds.isNotEmpty(), manualMode = false)) {
			logger.warn {
				"The hold clock ends the run at t=${world.simTime()}: the hold table stayed non-empty for longer than " +
					"${clock.boundSimSeconds} s of simulated time; held: ${holds.keys.joinToString()}"
			}
			runs?.endRunByWatchdog(WatchdogStopCause.DISPATCHER_IDLE)
		}
	}

	override fun heldTrainsWithoutRoute(): List<String> =
		holds.keys.filter { world.isActive(it) && !world.hasRouteAhead(it) }

	/** Whether [hold] ends now; for a give-way hold it first updates the hold's latch and its forTrainSeen flag. */
	private fun isDue(hold: Hold): Boolean =
		when (val release = hold.release) {
			is HoldRelease.AtSimTime -> {
				world.simTime() >= release.simTime
			}

			HoldRelease.OnRelease -> {
				false
			}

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
		holdEnds[trainId] = world.simTime()
		// Issue #1484 (ruling H3): the mark goes first, on every branch below, and the clocks restart from now.
		val suppressed = world.proceedSuppressed(hold.signal)
		world.unmarkHeld(hold.signal)
		world.thawClocks(trainId)
		if (!(hold.proceedAtInstall || suppressed) || !world.isActive(trainId)) return
		if (world.holdSignalOf(trainId) != hold.signal) return
		if (!world.reclearForRoute(trainId, hold.signal)) {
			val reason =
				if (world.isEmergencyStopped(hold.signal)) {
					"an emergency stop latched it, and only a dispatcher route set from it lifts the latch"
				} else {
					"no reserved route of the train starts at it any more"
				}
			logger.warn { "The hold of train '$trainId' ended, but signal '${hold.signal}' stays at STOP: $reason" }
		}
	}

	/**
	 * Forgets the ended run's holds and drops the latch subscription (Issue #1483), on the simulation thread at
	 * `RunEnded`: a hold never outlives its run, and the next run's first give-way hold subscribes afresh, so no
	 * listener accumulates. No signal aspect is touched: the run is over, and its signals are not this port's to clear.
	 * The held marks of the holds are dropped and the expiry clocks cleared (Issue #1484).
	 */
	internal fun forgetRun() {
		holds.forEach { (train, hold) ->
			world.unmarkHeld(hold.signal)
			world.thawClocks(train)
		}
		// After the thaws: the next run starts at t = 0, so no floor or frozen clock of this run may outlive it.
		world.clearClocks()
		holds.clear()
		holdEnds.clear()
		holdClock?.reset()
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
