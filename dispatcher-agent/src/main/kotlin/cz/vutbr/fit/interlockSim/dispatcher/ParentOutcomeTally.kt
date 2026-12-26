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

import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedDecision
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import java.util.IdentityHashMap

/**
 * The routed parents of several low-level commands on their way through one drain (Issue #1572, ruling R37 Q1):
 * the mode gate's answer, asked once per parent, and what came of each part, so the parent is reported once.
 *
 * A parent's commands are all in one batch (the routing thread posts one batch per cycle, and the drain takes a
 * batch whole), so every parent is finished within the drain that takes its batch; [unfinished] hands the drain the
 * parents whose registered parts did not all reach it, which it reports as cut short. Simulation thread only.
 *
 * @since Issue #1572 (Goal 9B)
 */
internal class ParentOutcomeTally {
	private val open: MutableMap<RoutedDecision, ParentReport> = IdentityHashMap()

	/**
	 * Whether the mode gate lets [parent] through: [ask]ed at its first part, remembered for the rest. [parts] is
	 * the number of its registered commands.
	 */
	fun gateOpen(
		parent: RoutedDecision,
		parts: Int,
		ask: () -> Boolean
	): Boolean {
		val report = reportOf(parent, parts)
		return report.gateOpen ?: ask().also { report.gateOpen = it }
	}

	/** Notes the [commit] of one part of [parent]; returns the report when it was the parent's last part. */
	fun note(
		parent: RoutedDecision,
		parts: Int,
		commit: CommandCommit
	): ParentReport? {
		val report = reportOf(parent, parts)
		report.seen++
		val denial = denialOf(commit.result)
		when {
			// A part the gate dropped is no refusal: the gate drops the whole parent, which reports nothing.
			report.gateOpen == false -> {
				Unit
			}

			denial == null -> {
				report.carried++
				report.noteChanged(commit.command, commit.result)
				(commit.command as? LowLevelCommand.SetRoute)?.let { report.standsAt = it.toName }
			}

			report.denial == null -> {
				report.denial = denial
				val route = commit.command as? LowLevelCommand.SetRoute
				report.firstRefusedTo = route?.toName
				// Issue #1639 review: a chain refused at its first route, with nothing carried out before it, stops
				// the train at that route's start signal; the line names the route and the signal, as for a later one.
				if (route != null && route.afterSetRouteOf == null && report.carried == 0) report.standsAt = route.fromName
			}
		}
		if (report.seen < report.parts) return null
		open.remove(parent)
		return report
	}

	/**
	 * The parents of this drain whose registered parts did not all reach it, removed; each carries the refusal of
	 * its first refused part or, failing one, a `DROPPED_INVALID` naming the parts that never came.
	 */
	fun unfinished(): List<ParentReport> {
		val cut = open.values.toList()
		open.clear()
		cut.forEach { report ->
			if (report.denial == null) {
				report.denial =
					Denial.Plain(
						DenialCode.DROPPED_INVALID,
						"${report.parts - report.seen} of ${report.parts} part(s) of the command never reached the drain"
					)
			}
		}
		return cut
	}

	private fun reportOf(
		parent: RoutedDecision,
		parts: Int
	): ParentReport = open.getOrPut(parent) { ParentReport(parent, parts) }
}

/**
 * What came of one routed parent of several parts (Issue #1572).
 *
 * @property parent the parent decision
 * @property parts the number of its registered commands
 */
internal class ParentReport(
	val parent: RoutedDecision,
	val parts: Int
) {
	/** The mode gate's answer; `null` while no part asked it (a stale batch never asks). */
	var gateOpen: Boolean? = null

	/** The parts noted so far. */
	var seen: Int = 0

	/** The parts carried out so far (Issue #1639: a chain refused at its head with none before it). */
	var carried: Int = 0

	/** The first refusal in drain order, or `null` while every part noted was carried out. */
	var denial: Denial? = null

	/** What the carried-out parts changed, in drain order; `null` holds the place of the routes set ([routesSet]). */
	private val changed: MutableList<String?> = mutableListOf()

	/** The granted `SetRoute` parts, in drain order, with what each changed (Issue #1639). */
	private val routesSet: MutableList<Pair<LowLevelCommand.SetRoute, String>> = mutableListOf()

	/**
	 * What the carried-out parts changed, in drain order, from their success stamps. The routes a chain set are one
	 * entry where the first of them stands (Issue #1639 review): one route names itself, several name their count,
	 * the first signal and the last target, so the line of a long chain stays readable and within its token cap.
	 */
	val stillChanged: List<String>
		get() = changed.map { it ?: routesSetText() }

	/** Notes what the carried-out [command] changed, read from its success stamp [result] ([changedBy]). */
	fun noteChanged(
		command: LowLevelCommand,
		result: CommitResult
	) {
		val text = changedBy(command, result) ?: return
		if (command !is LowLevelCommand.SetRoute) {
			changed += text
			return
		}
		if (routesSet.isEmpty()) changed += null
		routesSet += command to text
	}

	private fun routesSetText(): String =
		routesSet.singleOrNull()?.second
			?: "${routesSet.size} routes set, ${routesSet.first().first.fromName} -> ${routesSet.last().first.toName}"

	/**
	 * Where the train of a broken chain stands (Issue #1639): the target of the last route a part set, or the start
	 * signal of a chain refused at its first route with no part carried out before it; `null` otherwise.
	 */
	var standsAt: String? = null

	/** The target of the first refused route part (Issue #1639: the route where a chain broke), or `null`. */
	var firstRefusedTo: String? = null

	/** Whether the gate dropped the parent: nothing of it is reported. */
	val gateDropped: Boolean get() = gateOpen == false
}

/**
 * What the carried-out [command] changed, read from its success stamp [result] (Issue #1572), or `null` when it
 * changed nothing (a release that freed nothing, a hold with no lifecycle port).
 */
internal fun changedBy(
	command: LowLevelCommand,
	result: CommitResult
): String? =
	when (result) {
		CommitResult.Admitted -> "train ${trainOf(command)} admitted"
		CommitResult.Held -> "train ${trainOf(command)} held"
		is CommitResult.RouteReleased -> released(command, result)
		is CommitResult.RouteRequested -> (result.result as? RouteRequestResult.Reserved)?.let { routeSet(command) }
		CommitResult.Done -> done(command)
		is CommitResult.EmergencyStopped -> "signal ${result.signal} put to STOP"
		CommitResult.NoTrainLifecyclePort, is CommitResult.Refused, is CommitResult.NotCarried -> null
	}

private fun released(
	command: LowLevelCommand,
	result: CommitResult.RouteReleased
): String? {
	val release = result.release
	// Issue #1572 review: [RouteRelease.changedState], not [anyReleased]: a release that left the network
	// unchanged - a refused release, or the approach-lock deferral window of a repeated reroute - names
	// nothing, or the parent would tell the model it changed the network when it changed nothing.
	if (!release.changedState) return null
	val what =
		when (command) {
			is LowLevelCommand.ReleaseRoute -> releasedRoutes(release.chainRouteIds.ifEmpty { listOf(command.routeId) })
			is LowLevelCommand.ReleaseTrainRoutes -> "routes of train ${command.train} released"
			else -> "${command::class.simpleName} released"
		}
	return if (release.deferred) "$what, blocks ${release.deferredBlockIds.joinToString(", ")} kept" else what
}

/** At most this many released route ids are named one by one; a longer chain names its ends and its count. */
private const val NAMED_CHAIN_IDS = 3

/**
 * The released routes of a release by id: every route of its chain (ADR part 2 §2.4, Issue #1639), the given route
 * first; a chain longer than [NAMED_CHAIN_IDS] names its first and last route and the count, within the token cap of
 * a result line (ADR part 2 §2.3).
 */
private fun releasedRoutes(ids: List<String>): String =
	when {
		ids.size == 1 -> "route ${ids.single()} released"
		ids.size <= NAMED_CHAIN_IDS -> "routes ${ids.joinToString(", ")} released"
		else -> "routes ${ids.first()} to ${ids.last()} (${ids.size}) released"
	}

private fun routeSet(command: LowLevelCommand): String =
	when (command) {
		is LowLevelCommand.SetRoute -> {
			"route ${command.fromName} -> ${command.toName} of train ${command.train} set"
		}

		is LowLevelCommand.RequestTrainRoute -> {
			"route ${command.fromName} -> ${command.toName} of train ${command.train} set"
		}

		else -> {
			"${command::class.simpleName} set"
		}
	}

private fun done(command: LowLevelCommand): String =
	when (command) {
		is LowLevelCommand.SetSwitch -> "switch ${command.switchName} set to ${command.conf}"
		is LowLevelCommand.ReleaseHold -> "hold of train ${command.train} released"
		is LowLevelCommand.RenewRoute -> "route ${command.routeId} renewed"
		else -> "${command::class.simpleName} carried out"
	}

private fun trainOf(command: LowLevelCommand): String =
	when (command) {
		is LowLevelCommand.AdmitTrain -> command.train
		is LowLevelCommand.Hold -> command.train
		is LowLevelCommand.EmergencyHold -> command.train
		else -> command::class.simpleName ?: "?"
	}
