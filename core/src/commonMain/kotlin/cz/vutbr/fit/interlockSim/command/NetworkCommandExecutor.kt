/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command

import cz.vutbr.fit.interlockSim.ports.AdmissionOutcome
import cz.vutbr.fit.interlockSim.ports.EmergencyWorld
import cz.vutbr.fit.interlockSim.ports.HoldOutcome
import cz.vutbr.fit.interlockSim.ports.NO_HOLD_TO_RELEASE
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.ReleasedRouteState
import cz.vutbr.fit.interlockSim.ports.RouteRecheck
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.TrainLifecyclePort
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/**
 * The [LowLevelCommandExecutor] of every arm: each low-level command goes to the port call that carries it
 * out today, on the simulation thread at the drain (command-model ADR part 2 §2.4).
 *
 * | Command | Port call |
 * |---|---|
 * | `SetRoute`, no precondition (the inline `ReservePath`) | [NetworkActuatorPort.requestRoute], three arguments, as today |
 * | `SetRoute` with a precondition (V2) | the four-argument [NetworkActuatorPort.requestRoute] with a [RouteRecheck] at D (#1465) |
 * | `RequestTrainRoute` (V1) | [NetworkActuatorPort.requestRoute], three arguments, as today |
 * | `ReleaseTrainRoutes` (V1) | [NetworkActuatorPort.releaseRouteDetailed]; a deferral is registered ([NetworkActuatorPort.registerDeferredTrainCancel]) |
 * | `ReleaseRoute` | [NetworkActuatorPort.releaseRouteById]; a route that went or was entered between N and D is `PRECONDITION_CHANGED`; a deferral is registered ([NetworkActuatorPort.registerDeferredRouteCancel]) |
 * | `AdmitTrain` | [admitTrain]; an approval that admits nobody is refused with its reason ([AdmissionOutcome.Refused], #1923) |
 * | `Hold` | [TrainLifecyclePort.hold] with its release (#1483) |
 * | `ReleaseHold` | [TrainLifecyclePort.releaseHold] (#1483) |
 * | `RenewRoute` | [NetworkActuatorPort.renewRouteById] (#1589); a route that died between N and D is `PRECONDITION_CHANGED` |
 * | `SetSwitch` | refused `CONFLICT` when [switchConditions] reads it locked, occupied or flank-protected; else [NetworkActuatorPort.setSwitchPosition]. Without a reader it is refused `CONFLICT`: a move that cannot be checked against the ADR's conditions is not made |
 *
 * **Deferred cancels (Issue #1664).** A cancel approach locking deferred (blocks kept, not a refusal) is registered with
 * the command's author, here and nowhere else, and the kernel completes it by itself once the booking window has ended
 * and no train is in approach (the time release, *časové rušení závěru*). The emergency cancel (E2) registers too.
 *
 * A restricting command in the routing queue is refused: it travels on the emergency channel ([executeEmergency], #1484). Without a
 * [trainLifecyclePort] a `Hold` is [CommitResult.NoTrainLifecyclePort] and a `ReleaseHold` is refused `NO_ROUTE_HELD`:
 * nothing is held.
 *
 * **Emergency channel (Issue #1484; ADR part 2 §2.6; the traffic-simulation-expert ruling on #1484).** The codes are
 * all COMMIT-stage; no new code:
 *
 * | Case | What is done | Result |
 * |---|---|---|
 * | E0: not `EmergencyCancel`/`EmergencyHold` | nothing | `DROPPED_INVALID` (NEVER) |
 * | E1: route id not live | nothing | `DROPPED_INVALID` (NEVER) |
 * | E2: route not entered | the chain cancel (`releaseRouteById`, which puts the chain's signals to STOP after reading the approach lock), then its start signal latched at STOP | the release; an untrimmable chain is `RELEASE_REFUSED` (WAIT), the STOP stands |
 * | E3: route entered | the next signal ahead of its train to STOP (latched); the release half refused | [CommitResult.EmergencyStopped] with `RELEASE_REFUSED` (WAIT) |
 * | E4: route entered, no signal left ahead | nothing | `DROPPED_INVALID` (NEVER) |
 * | E5: `EmergencyHold` the port refuses | nothing | `DROPPED_INVALID` (NEVER) |
 *
 * An emergency cancel is restricting only under the ideal-stop invariant (B1, `docs/INTERLOCKING_SCOPE_LIMITATIONS.md`):
 * a train meeting the STOP stands at the clearance line. Review this if braking physics changes. A STOP of the channel
 * is latched; only a dispatcher route set from that signal (`SetRoute`, `RequestTrainRoute`) lifts it, at commit and
 * before the route is configured, or the run end clears it. A route request that is not granted latches it again.
 *
 * @param admitTrain admits a queued train and says what came of it (`ShuntingLoop.approveQueuedTrain`)
 * @param trainLifecyclePort the hold port; `null` for an arm without one
 * @param switchConditions the live switch reading `SetSwitch` is refused on. Every arm wiring builds
 *   [EnvironmentSwitchConditions]; without a reader `SetSwitch` is refused (the port alone checks only the
 *   lock, so an occupied, unlocked switch could otherwise be thrown)
 * @param emergencyWorld the live railway of the emergency channel (Issue #1484); without it an emergency cancel is
 *   refused `DROPPED_INVALID`, and no STOP latch is lifted
 * @since Issue #1480 (Goal 9B SP5.7)
 */
class NetworkCommandExecutor(
	private val actuator: NetworkActuatorPort,
	private val admitTrain: (String) -> AdmissionOutcome,
	private val trainLifecyclePort: TrainLifecyclePort? = null,
	private val switchConditions: SwitchConditionReader? = null,
	private val emergencyWorld: EmergencyWorld? = null
) : LowLevelCommandExecutor,
	EmergencyCommandExecutor {
	override fun execute(
		command: LowLevelCommand,
		snapshotTick: Long,
		drainTick: Long
	): CommitResult =
		when (command) {
			is LowLevelCommand.SetRoute -> {
				routeFrom(command.fromName, drainTick) {
					val precondition = command.precondition
					if (precondition == null) {
						actuator.requestRoute(command.train, command.fromName, command.toName)
					} else {
						actuator.requestRoute(
							command.train,
							command.fromName,
							command.toName,
							RouteRecheck(precondition, drainTick, replacesRouteId = command.afterReleaseOf)
						)
					}
				}
			}

			is LowLevelCommand.RequestTrainRoute -> {
				routeFrom(command.fromName, drainTick) {
					actuator.requestRoute(command.train, command.fromName, command.toName)
				}
			}

			is LowLevelCommand.ReleaseTrainRoutes -> {
				val release = actuator.releaseRouteDetailed(command.train)
				if (release.isDeferral()) actuator.registerDeferredTrainCancel(command.train, command.author)
				CommitResult.RouteReleased(release)
			}

			is LowLevelCommand.ReleaseRoute -> {
				releaseById(command, snapshotTick, drainTick)
			}

			is LowLevelCommand.AdmitTrain -> {
				when (val outcome = admitTrain(command.train)) {
					AdmissionOutcome.Admitted -> CommitResult.Admitted
					is AdmissionOutcome.Refused -> CommitResult.Refused(outcome.denial)
				}
			}

			is LowLevelCommand.Hold -> {
				hold(command)
			}

			is LowLevelCommand.ReleaseHold -> {
				releaseHold(command)
			}

			is LowLevelCommand.RenewRoute -> {
				renewById(command.routeId, snapshotTick, drainTick)
			}

			is LowLevelCommand.SetSwitch -> {
				setSwitch(command)
			}

			is LowLevelCommand.Restricting -> {
				refused(
					DenialCode.DROPPED_INVALID,
					"${command::class.simpleName} belongs on the emergency channel, not in a routing batch"
				)
			}
		}

	override fun executeEmergency(
		command: LowLevelCommand,
		drainTick: Long
	): CommitResult =
		when (command) {
			is LowLevelCommand.EmergencyCancel -> {
				emergencyCancel(command, drainTick)
			}

			is LowLevelCommand.EmergencyHold -> {
				emergencyHold(command)
			}

			else -> {
				refused(
					DenialCode.DROPPED_INVALID,
					"${command::class.simpleName} cannot travel on the emergency channel: it carries only " +
						"EmergencyCancel and EmergencyHold; nothing changed"
				)
			}
		}

	/**
	 * A dispatcher route request from [fromName] (Issue #1484, ruling E7): an emergency latch of the signal is lifted
	 * before the route is configured, so the route can clear it; when the route is not granted (any result but
	 * [RouteRequestResult.Reserved]: a denial, a precondition that no longer holds), the latch is set again and the
	 * signal kept at STOP; so is it when the request throws (a blank train name, a vanished route), the failure
	 * then leaving as it came (Issue #1484 review). Only the commit of a granted dispatcher route lifts a latch, and not
	 * one that an emergency act of the same drain [drainTick] set (Issue #1615): such a latch stays, and the signal with it.
	 */
	private fun routeFrom(
		fromName: String,
		drainTick: Long,
		request: () -> RouteRequestResult
	): CommitResult {
		val lifted = emergencyWorld?.liftEmergencyStop(fromName, drainTick) == true
		val result =
			try {
				request()
			} catch (e: Throwable) {
				if (lifted) emergencyWorld.relatchEmergencyStop(fromName)
				throw e
			}
		if (lifted && result !is RouteRequestResult.Reserved) emergencyWorld.relatchEmergencyStop(fromName)
		return CommitResult.RouteRequested(result)
	}

	/** Cases E1 to E4 of the class KDoc. */
	private fun emergencyCancel(
		command: LowLevelCommand.EmergencyCancel,
		drainTick: Long
	): CommitResult {
		val world =
			emergencyWorld
				?: return refused(DenialCode.DROPPED_INVALID, "No emergency channel is wired; nothing changed")
		val routeId = command.routeId
		val route =
			world.route(routeId)
				?: return refused(DenialCode.DROPPED_INVALID, "Route $routeId is not live; nothing changed")
		val train = route.trainId
		if (!route.entered) {
			// The chain cancel puts the chain's signals to STOP itself, newest route first, after it has read which
			// blocks a train may be committed to (the approach lock needs the proceed aspect as its evidence); a
			// STOP written before it would erase that evidence and free a block under a committed train. So the
			// release runs first, and the start signal is then latched at STOP, also when the release is refused.
			val release = actuator.releaseRouteById(routeId)
			if (release.isDeferral()) actuator.registerDeferredRouteCancel(routeId, command.author)
			val start = route.startName
			if (start != null && world.emergencyStop(start, train, drainTick)) {
				world.announce(train, start, command.author, "emergency cancel of route $routeId")
			}
			return CommitResult.RouteReleased(release)
		}
		val signal =
			world.nextSignalOf(train)
				?: return refused(DenialCode.DROPPED_INVALID, "No signal left ahead of train $train; nothing changed")
		if (!world.emergencyStop(signal, train, drainTick)) {
			return refused(DenialCode.DROPPED_INVALID, "Signal $signal cannot show STOP; nothing changed")
		}
		world.announce(train, signal, command.author, "emergency stop on entered route $routeId")
		return CommitResult.EmergencyStopped(
			signal,
			Denial.Plain(
				DenialCode.RELEASE_REFUSED,
				"Route $routeId of train $train is entered: signal $signal is at STOP, and the route is released " +
					"only by the passing train"
			)
		)
	}

	/** Case E5 and the upgrade of a held train to `OnRelease` (E6). */
	private fun emergencyHold(command: LowLevelCommand.EmergencyHold): CommitResult {
		val port = trainLifecyclePort ?: return CommitResult.NoTrainLifecyclePort
		return when (val outcome = port.holdForEmergency(command.train)) {
			HoldOutcome.Accepted -> {
				emergencyWorld?.let { world ->
					world.nextSignalOf(command.train)?.let { signal ->
						world.announce(command.train, signal, command.author, "emergency hold")
					}
				}
				CommitResult.Held
			}

			is HoldOutcome.Refused -> {
				CommitResult.Refused(outcome.denial)
			}
		}
	}

	private fun releaseById(
		command: LowLevelCommand.ReleaseRoute,
		snapshotTick: Long,
		drainTick: Long
	): CommitResult {
		val routeId = command.routeId
		val release = actuator.releaseRouteById(routeId)
		val change =
			when (release.routeState) {
				ReleasedRouteState.LIVE -> {
					if (release.isDeferral()) actuator.registerDeferredRouteCancel(routeId, command.author)
					return CommitResult.RouteReleased(release)
				}

				ReleasedRouteState.UNKNOWN -> {
					"is no longer live"
				}

				ReleasedRouteState.ENTERED -> {
					"has been entered"
				}
			}
		return CommitResult.Refused(
			Denial.PreconditionChanged(
				code = DenialCode.PRECONDITION_CHANGED,
				detail = "Route $routeId $change since the snapshot of tick $snapshotTick; nothing changed",
				conflictAt = ConflictElement(ConflictKind.ROUTE, routeId),
				n = snapshotTick,
				d = drainTick
			)
		)
	}

	/**
	 * A renewal by id (Issue #1589, ruling of the traffic-simulation-expert 2026-12-08): carried out it is
	 * [CommitResult.Done]; an id that died between N and D (freed, or released by an automatic, which never revives
	 * it) is `PRECONDITION_CHANGED`, as the commit of `ReleaseRoute`. `NO_ROUTE_HELD` stays a pre-check code.
	 */
	private fun renewById(
		routeId: String,
		snapshotTick: Long,
		drainTick: Long
	): CommitResult {
		if (actuator.renewRouteById(routeId).live) return CommitResult.Done
		return CommitResult.Refused(
			Denial.PreconditionChanged(
				code = DenialCode.PRECONDITION_CHANGED,
				detail = "Route $routeId is no longer live since the snapshot of tick $snapshotTick; nothing renewed",
				conflictAt = ConflictElement(ConflictKind.ROUTE, routeId),
				n = snapshotTick,
				d = drainTick
			)
		)
	}

	private fun hold(command: LowLevelCommand.Hold): CommitResult {
		val port = trainLifecyclePort ?: return CommitResult.NoTrainLifecyclePort
		return when (val outcome = port.hold(command.train, command.release)) {
			HoldOutcome.Accepted -> CommitResult.Held
			is HoldOutcome.Refused -> CommitResult.Refused(outcome.denial)
		}
	}

	private fun releaseHold(command: LowLevelCommand.ReleaseHold): CommitResult {
		val port =
			trainLifecyclePort
				?: return refused(DenialCode.NO_ROUTE_HELD, NO_HOLD_TO_RELEASE)
		return when (val outcome = port.releaseHold(command.train)) {
			HoldOutcome.Accepted -> CommitResult.Done
			is HoldOutcome.Refused -> CommitResult.Refused(outcome.denial)
		}
	}

	private fun setSwitch(command: LowLevelCommand.SetSwitch): CommitResult {
		val reader =
			switchConditions
				?: return refusedSwitch(
					command,
					"The state of switch '${command.switchName}' cannot be checked: no switch-condition reader is wired," +
						" so it was not moved"
				)
		val reason =
			when (reader.conditionOf(command.switchName)) {
				SwitchCondition.FREE -> {
					null
				}

				SwitchCondition.UNKNOWN -> {
					return refused(DenialCode.UNRESOLVED_ENDPOINT, "Unknown switch '${command.switchName}'")
				}

				SwitchCondition.LOCKED_IN_ROUTE -> {
					"is locked in a route"
				}

				SwitchCondition.OCCUPIED -> {
					"is occupied"
				}

				SwitchCondition.FLANK_PROTECTED -> {
					"is held as flank protection"
				}
			}
		if (reason == null && actuator.setSwitchPosition(command.switchName, command.conf)) return CommitResult.Done
		// Two truthful refusals, not one: the reader names the live condition that held the switch, and the
		// port's `false` to a free move means the switch does not exist there or cannot change its own
		// configuration (DefaultNetworkActuatorPort.setSwitchPosition). A locked switch keeps the reader's line.
		val detail =
			if (reason != null) {
				"Switch '${command.switchName}' $reason"
			} else {
				"Switch '${command.switchName}' does not exist or cannot change its configuration"
			}
		return refusedSwitch(command, "$detail; it was not moved")
	}

	private fun refused(
		code: DenialCode,
		detail: String
	): CommitResult = CommitResult.Refused(Denial.Plain(code, detail))

	/** The `CONFLICT` switch denial (class WAIT, `conflictAt` = the switch): the switch was not moved. */
	private fun refusedSwitch(
		command: LowLevelCommand.SetSwitch,
		detail: String
	): CommitResult =
		CommitResult.Refused(
			Denial.Contention(
				code = DenialCode.CONFLICT,
				detail = detail,
				conflictAt = ConflictElement(ConflictKind.SWITCH, command.switchName, required = command.conf)
			)
		)
}

/**
 * The live state of one switch a single switch operation must respect (ADR part 2 §2.4), first match in
 * the ADR's order: locked in a route, occupied, held as flank protection.
 *
 * @since Issue #1480 (Goal 9B SP5.7)
 */
enum class SwitchCondition {
	/** No switch has that name. */
	UNKNOWN,

	/** Free to move. */
	FREE,

	/** Locked in a set route. */
	LOCKED_IN_ROUTE,

	/** A train stands on a section the switch bounds. */
	OCCUPIED,

	/** Held as flank protection of a route. */
	FLANK_PROTECTED
}

/**
 * Reads [SwitchCondition] live, on the simulation thread, at the drain.
 *
 * @since Issue #1480 (Goal 9B SP5.7)
 */
fun interface SwitchConditionReader {
	/** The condition of the switch named [switchName] now. */
	fun conditionOf(switchName: String): SwitchCondition
}

/**
 * A release the kernel deferred by approach locking (Issue #1664): blocks kept, and not the refusal of an untrimmable
 * PathInfo, which a repeat does not help. Only such a release is registered for the kernel to complete.
 */
private fun RouteRelease.isDeferral(): Boolean = deferredBlockIds.isNotEmpty() && refused == null
