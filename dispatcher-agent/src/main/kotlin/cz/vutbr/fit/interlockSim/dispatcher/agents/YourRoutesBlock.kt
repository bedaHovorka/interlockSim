/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import kotlin.math.floor

/**
 * The YOUR ROUTES block of the V2 cycle message (Issue #1249). Under owner ruling R6 the LLM observation, not a rule
 * filter, is what tells the model when a route expires. The block consumes expiry deadlines (`ExpiryDeadlineQuery`),
 * not `ReservationExpired` events: it shows every live route of the snapshot
 * ([cz.vutbr.fit.interlockSim.ports.SimulationSnapshot.routes], queued and exited owners included, command-model ADR
 * part 1b O6) so the model can renew or cancel a route before the expiry acts.
 *
 * One line per route: the id, the owner, `from -> to`, the state, the age since the route was set and its renewal
 * count (the #1589 route record; a renewal never resets the set second), and `expires_in_s`, the owner's deadline
 * minus the snapshot time, floored to whole seconds. The deadline is the earlier of the kernel's
 * ([RouteReading.expiresAtSimTime], rows C1 and C2) and the orphan sweeper's ([extraDeadline], rows C4 and C5;
 * agent-architect ruling D3 on #1249): for a train creeping inside one block the kernel's C2 clock keeps restarting
 * while the sweeper's C5 clock runs. The clocks are per train (traffic-simulation-expert ruling on #1589), so every
 * route of one owner shows the same value; `none` when no clock runs on the owner. An ORPHAN owner shows 0 whatever
 * the clocks say: the sweeper releases an owner that is neither active nor queued at its next step.
 *
 * **Where the value is conservative:** a deadline can lie in the past while nothing acts on it: during the sweeper's
 * back-off after a refused release (#1258) and while the kernel's or the sweeper's release is deferred and retried
 * (approach-locking deferral). The block then shows `expires_in_s=0, EXPIRES SOON` (floored at 0) for a route that
 * still stands; it can understate the time left, never overstate it. Likewise an ORPHAN owner shows 0 even when no
 * sweeper is wired ([extraDeadline] reads none) and nothing would release it; production always wires one.
 *
 * **Order (ruling D2):** soonest `expires_in_s` first, `none` last, ties by route id, so a cut drops the routes with
 * the most time left and its left-out line says the hidden routes still expire. The header explains the fields and flags once, so a line
 * stays short (the block has a budget of its own).
 *
 * - **State:** `occupied` when a train stands on a section of the route, else `approach` before the train entered it
 *   and `clear` after.
 * - **ORPHAN:** the owner is neither an active nor a queued train, so no train needs the route; `expires_in_s=0`.
 * - **EXPIRES SOON:** `expires_in_s` is at most [warningLeadSimSeconds], the model profile's warning lead time in
 *   simulated seconds (#1587; never a constant here). `null` (a profile without one) flags nothing.
 *
 * The block, header included, is cut to the [PromptPart.YOUR_ROUTES] budget by [PromptBudget.fitLines] and recorded
 * on the cycle's [CyclePromptCuts]. The header counts in that budget, not in [PromptPart.CYCLE_FRAME] as the history
 * block's header does: it is too big for V2's 250-token frame budget. No live route renders nothing. V1 never renders it: its cycle message stays byte-equal.
 *
 * @property warningLeadSimSeconds The model profile's warning lead time, simulated seconds, or `null`.
 * @property extraDeadline The orphan sweeper's deadline of an owner's holding (`OrphanReservationSweeper.deadlineOf`),
 *   `null` when it runs no clock; the default reads none.
 */
class YourRoutesBlock(
	val warningLeadSimSeconds: Double? = null,
	val extraDeadline: (String) -> Double? = { null }
) {
	/** The block for [observation] within [budget], or the empty string when the snapshot holds no live route. */
	fun render(
		observation: DispatchObservation,
		budget: PromptBudget,
		cuts: CyclePromptCuts?
	): String {
		val routes = observation.snapshot.routes
		if (routes.isEmpty()) return ""
		val now = observation.snapshot.simTime
		val expiresInByOwner =
			routes.map { it.trainId }.distinct().associateWith { owner ->
				if (isOrphan(owner, observation)) {
					// The orphan sweeper releases an unknown owner's holding at its next step (ruling D3).
					0L
				} else {
					val kernel = routes.first { it.trainId == owner }.expiresAtSimTime
					listOfNotNull(kernel, extraDeadline(owner)).minOrNull()?.let { maxOf(0L, floor(it - now).toLong()) }
				}
			}
		val ordered =
			routes.sortedWith(
				compareBy<RouteReading>({ expiresInByOwner[it.trainId] ?: Long.MAX_VALUE }, { routeNumber(it.routeId) })
			)
		val fitted =
			budget.fitLines(
				PromptPart.YOUR_ROUTES,
				ordered.map { line(it, expiresInByOwner[it.trainId], observation) },
				header = HEADER
			) { "… $it more routes not shown (they still expire; the soonest are listed above)" }
		if (fitted.cut) cuts?.record(PromptPart.YOUR_ROUTES)
		return buildString {
			appendLine(HEADER)
			fitted.lines.forEach { appendLine(it) }
		}
	}

	private fun line(
		route: RouteReading,
		expiresIn: Long?,
		observation: DispatchObservation
	): String {
		val age = floor(observation.snapshot.simTime - route.setAtSimTime).toLong()
		val expiry = expiresIn?.toString() ?: "none"
		val flags =
			buildList {
				if (expiresIn != null && warningLeadSimSeconds != null && expiresIn <= warningLeadSimSeconds) {
					add("EXPIRES SOON")
				}
				if (isOrphan(route.trainId, observation)) add("ORPHAN")
			}
		return "- ${route.routeId} ${route.trainId}: ${route.fromName} -> ${route.toName}, " +
			"${state(route, observation)}, age $age s, renewed ${route.renewals}, expires_in_s=$expiry" +
			flags.joinToString("") { ", $it" }
	}

	private fun state(
		route: RouteReading,
		observation: DispatchObservation
	): String {
		val occupied =
			observation.snapshot.blocks.any {
				it.sectionId in route.sectionIds && it.state == TrackFacility.State.OCCUPIED
			}
		return when {
			occupied -> "occupied"
			route.entered -> "clear"
			else -> "approach"
		}
	}

	private fun isOrphan(
		trainId: String,
		observation: DispatchObservation
	): Boolean =
		observation.snapshot.trainPositions.none { it.trainId == trainId } &&
			observation.unapprovedTrains.none { it.trainId == trainId }

	/** The number of a route id `R<n>`, for the tie order; an id of another form sorts last. */
	private fun routeNumber(routeId: String): Long = routeId.removePrefix("R").toLongOrNull() ?: Long.MAX_VALUE

	private companion object {
		const val HEADER: String =
			"YOUR ROUTES (id owner: from -> to, state, age since set, renewals, seconds to expiry; the expiry clock " +
				"runs per train, none: no clock runs; the owner is shown for information only: renew_route or " +
				"cancel_route a route by its id before its expires_in_s reaches 0; EXPIRES SOON: do it this cycle; " +
				"ORPHAN: no train needs the route):"
	}
}
