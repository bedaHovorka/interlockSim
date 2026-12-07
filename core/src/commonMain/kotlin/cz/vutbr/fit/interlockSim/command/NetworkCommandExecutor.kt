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

import cz.vutbr.fit.interlockSim.ports.HoldOutcome
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.ReleasedRouteState
import cz.vutbr.fit.interlockSim.ports.RouteRecheck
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
 * | `ReleaseTrainRoutes` (V1) | [NetworkActuatorPort.releaseRouteDetailed] |
 * | `ReleaseRoute` | [NetworkActuatorPort.releaseRouteById]; a route that went or was entered between N and D is `PRECONDITION_CHANGED` |
 * | `AdmitTrain` | [admitTrain] |
 * | `Hold` | [TrainLifecyclePort.hold] with its release (#1483) |
 * | `ReleaseHold` | [TrainLifecyclePort.releaseHold] (#1483) |
 * | `SetSwitch` | refused `CONFLICT` when [switchConditions] reads it locked, occupied or flank-protected; else [NetworkActuatorPort.setSwitchPosition]. Without a reader it is refused `CONFLICT`: a move that cannot be checked against the ADR's conditions is not made |
 *
 * Refused until their leaf lands, changing nothing: `RenewRoute` (no kernel renew yet) and a restricting
 * command in the routing queue (the emergency channel, #1484). Without a [trainLifecyclePort] a `Hold` is
 * [CommitResult.NoTrainLifecyclePort] and a `ReleaseHold` is refused `NO_ROUTE_HELD`: nothing is held.
 *
 * @param admitTrain admits a queued train (`ShuntingLoop.approveQueuedTrain`)
 * @param trainLifecyclePort the hold port; `null` for an arm without one
 * @param switchConditions the live switch reading `SetSwitch` is refused on. Every arm wiring builds
 *   [EnvironmentSwitchConditions]; without a reader `SetSwitch` is refused (the port alone checks only the
 *   lock, so an occupied, unlocked switch could otherwise be thrown)
 * @since Issue #1480 (Goal 9B SP5.7)
 */
class NetworkCommandExecutor(
	private val actuator: NetworkActuatorPort,
	private val admitTrain: (String) -> Unit,
	private val trainLifecyclePort: TrainLifecyclePort? = null,
	private val switchConditions: SwitchConditionReader? = null
) : LowLevelCommandExecutor {
	override fun execute(
		command: LowLevelCommand,
		snapshotTick: Long,
		drainTick: Long
	): CommitResult =
		when (command) {
			is LowLevelCommand.SetRoute -> {
				val precondition = command.precondition
				val result =
					if (precondition == null) {
						actuator.requestRoute(command.train, command.fromName, command.toName)
					} else {
						actuator.requestRoute(
							command.train,
							command.fromName,
							command.toName,
							RouteRecheck(precondition, drainTick)
						)
					}
				CommitResult.RouteRequested(result)
			}
			is LowLevelCommand.RequestTrainRoute ->
				CommitResult.RouteRequested(actuator.requestRoute(command.train, command.fromName, command.toName))
			is LowLevelCommand.ReleaseTrainRoutes -> CommitResult.RouteReleased(actuator.releaseRouteDetailed(command.train))
			is LowLevelCommand.ReleaseRoute -> releaseById(command.routeId, snapshotTick, drainTick)
			is LowLevelCommand.AdmitTrain -> {
				admitTrain(command.train)
				CommitResult.Admitted
			}
			is LowLevelCommand.Hold -> hold(command)
			is LowLevelCommand.ReleaseHold -> releaseHold(command)
			is LowLevelCommand.RenewRoute ->
				refused(DenialCode.DROPPED_INVALID, "Route ${command.routeId} cannot be renewed: no kernel renewal yet")
			is LowLevelCommand.SetSwitch -> setSwitch(command)
			is LowLevelCommand.Restricting ->
				refused(
					DenialCode.DROPPED_INVALID,
					"${command::class.simpleName} belongs on the emergency channel, not in a routing batch"
				)
		}

	private fun releaseById(
		routeId: String,
		snapshotTick: Long,
		drainTick: Long
	): CommitResult {
		val release = actuator.releaseRouteById(routeId)
		val change =
			when (release.routeState) {
				ReleasedRouteState.LIVE -> return CommitResult.RouteReleased(release)
				ReleasedRouteState.UNKNOWN -> "is no longer live"
				ReleasedRouteState.ENTERED -> "has been entered"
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
				?: return refused(DenialCode.NO_ROUTE_HELD, "No hold to release: train '${command.train}' is not held")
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
				SwitchCondition.FREE -> null
				SwitchCondition.UNKNOWN ->
					return refused(DenialCode.UNRESOLVED_ENDPOINT, "Unknown switch '${command.switchName}'")
				SwitchCondition.LOCKED_IN_ROUTE -> "is locked in a route"
				SwitchCondition.OCCUPIED -> "is occupied"
				SwitchCondition.FLANK_PROTECTED -> "is held as flank protection"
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
