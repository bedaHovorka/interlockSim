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
 * | `Hold` for a duration (today's `HoldTrain`) | [TrainLifecyclePort.holdTrain], unchanged |
 * | `SetSwitch` | refused `CONFLICT` when [switchConditions] reads it locked, occupied or flank-protected; else [NetworkActuatorPort.setSwitchPosition] |
 *
 * Refused until their leaf lands, changing nothing: the give-way and emergency holds and `ReleaseHold` (the
 * hold table, #1483), `RenewRoute` (no kernel renew yet) and a restricting command in the routing queue
 * (the emergency channel, #1484).
 *
 * @param admitTrain admits a queued train (`ShuntingLoop.approveQueuedTrain`)
 * @param trainLifecyclePort the hold port; `null` for an arm without one, as today
 * @param switchConditions the live switch reading `SetSwitch` is refused on; `null` leaves it to the port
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
			is LowLevelCommand.ReleaseHold ->
				refused(DenialCode.NO_ROUTE_HELD, "No hold to release: train '${command.train}' is not held")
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
		val release = command.release
		if (release !is HoldRelease.ForDuration) {
			return refused(
				DenialCode.DROPPED_INVALID,
				"A hold of train '${command.train}' released by $release needs the hold table, which is not there yet"
			)
		}
		val port = trainLifecyclePort ?: return CommitResult.NoTrainLifecyclePort
		return CommitResult.HoldRequested(port.holdTrain(command.train, release.seconds))
	}

	private fun setSwitch(command: LowLevelCommand.SetSwitch): CommitResult {
		val reason =
			when (switchConditions?.conditionOf(command.switchName) ?: SwitchCondition.FREE) {
				SwitchCondition.FREE -> null
				SwitchCondition.UNKNOWN ->
					return refused(DenialCode.UNRESOLVED_ENDPOINT, "Unknown switch '${command.switchName}'")
				SwitchCondition.LOCKED_IN_ROUTE -> "is locked in a route"
				SwitchCondition.OCCUPIED -> "is occupied"
				SwitchCondition.FLANK_PROTECTED -> "is held as flank protection"
			}
		if (reason == null && actuator.setSwitchPosition(command.switchName, command.conf)) return CommitResult.Done
		return CommitResult.Refused(
			Denial.Contention(
				code = DenialCode.CONFLICT,
				detail = "Switch '${command.switchName}' ${reason ?: "does not exist or is locked"}; it was not moved",
				conflictAt = ConflictElement(ConflictKind.SWITCH, command.switchName, required = command.conf)
			)
		)
	}

	private fun refused(
		code: DenialCode,
		detail: String
	): CommitResult = CommitResult.Refused(Denial.Plain(code, detail))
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
