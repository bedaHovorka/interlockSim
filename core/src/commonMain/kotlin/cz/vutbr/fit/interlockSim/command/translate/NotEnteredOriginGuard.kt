/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command.translate

import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.inOutNamesOf
import cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission
import cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission.LegalOrigins

/**
 * The origin rule for a train that has not entered the network, applied by the translator to the two commands
 * that name an origin, `ReservePath` and V1 `RequestRoute` (Issue #1657, ruling of the traffic-simulation-expert).
 *
 * A train that has not entered holds no block, so the kernel's contiguity check passes vacuously for it (ruling
 * D8). A route from a signal in the station then locks track the train cannot reach, and its entry route is
 * refused as non-contiguous: the train does not enter until the kernel expires the unusable route. The
 * dispatcher tools refuse such a route (`RequestRouteTool.queuedOriginError`, and V2 `set_route` plans from the
 * entry), but a script or a replay hands the commands to the translator directly. Every command source runs
 * through the translator, so the rule is applied here once for all of them. Two cases, both read from
 * [RouteRequestAdmission.legalOriginsOf]:
 *
 * - **Queued** (not active), holding no route: its [LegalOrigins.AtInOut] rule, the InOut it waits at. Once it
 *   holds a route (a through run pre-set from its entry InOut, `A -> zA` then `zA -> doB1`), the kernel's
 *   contiguity check judges the origin, as it does after the admission.
 * - **Approved but not entered, holding no route** (active, no front section, no live route in the snapshot):
 *   the timetable entry of its [LegalOrigins.AtEntry] or [LegalOrigins.AtSignal] rule. Its entry block was busy
 *   at the admission, so its footprint is still empty. Once it holds a route (its entry route), the kernel's
 *   contiguity check judges the origin again, as for a queued train.
 *
 * Every other case refuses nothing, and so does a route table without InOuts (D8's self-disable).
 *
 * The rule binds at translation time only: a batch of one control step shares one snapshot, so a release of the
 * train's entry route and a station-origin request for it in the same batch are not refused — at translation
 * the snapshot still shows the live entry route, and the release commits first. A script or a replay that wants
 * a cancellation and a new station-signal route in one step must send the request the next cycle; the raw
 * request rides past on the exemption and would re-create the #1657 stall until the kernel expires the route.
 */
internal object NotEnteredOriginGuard {
	/** The refusal of a route of [train] from [fromName], or `null` when the rule allows it. */
	fun refusalOf(
		view: PlanningView,
		train: String,
		fromName: String
	): Outcome? {
		val inOutNames = inOutNamesOf(view.routeTable)
		if (inOutNames.isEmpty()) return null
		val entry = entryOriginsOf(view, train, inOutNames) ?: return null
		if (fromName in entry) return null
		val where = if (entry.isEmpty()) "an entry InOut it does not report" else "its entry InOut ${entry.single()}"
		return refused(
			DenialCode.ORIGIN_NOT_AT_TRAIN_POSITION,
			"Train '$train' has not entered the network, so its route must start at $where, not at '$fromName'",
			alternatives = entry
		)
	}

	/** The entry InOut [train] must start at (empty when unknown: refuse every origin), or `null` when no rule binds. */
	private fun entryOriginsOf(
		view: PlanningView,
		train: String,
		inOutNames: Set<String>
	): List<String>? {
		val queued = view.snapshot.queuedTrains.firstOrNull { it.trainId == train }
		val rule = RouteRequestAdmission.legalOriginsOf(view.snapshot.snapshot, train, queued, inOutNames)
		if (rule is LegalOrigins.AtInOut) return if (view.routesOf(train).isEmpty()) rule.names.sorted() else null
		val perception = view.snapshot.snapshot.trainPerception(train) ?: return null
		if (perception.frontSectionName != null || view.routesOf(train).isNotEmpty()) return null
		val entry =
			when (rule) {
				is LegalOrigins.AtEntry -> rule.entryInOut
				is LegalOrigins.AtSignal -> rule.entryInOut
				else -> null
			}
		return entry?.let { listOf(it) }
	}
}
