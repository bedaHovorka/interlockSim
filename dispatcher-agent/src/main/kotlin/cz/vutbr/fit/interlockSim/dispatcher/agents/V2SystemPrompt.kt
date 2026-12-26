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

import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry

/**
 * The system prompt of [PromptVariant.V2], the minimum (Issue #1588; agent-architect, 2026-12-08).
 *
 * [PromptVariant.REVISED]'s framing and rules with the V2 tool procedure of [ToolSurface.V2]:
 * - no tool takes a `from`: the routing side works the origin out (ADR part 2 §2.3, "origin worked out by the
 *   routing side");
 * - the NEXT SECTION of an active train is offered as a `set_route` target;
 * - a route is named by its id `R<n>` in `cancel_route` and `renew_route`; a granted `set_route` outcome line
 *   names that id.
 *
 * The text never names `request_route` or a `from` argument (`V2PromptNamesNoV1ToolTest`). The STATION TOPOLOGY
 * block of this variant is [topologyText]: it lists the names a `set_route` target may take, with no V1 wording.
 *
 * @since Issue #1588
 */
object V2SystemPrompt {
	/** The V2 system prompt for at most [maxActions] actions a tick and a station cap of [cap] trains. */
	fun build(
		maxActions: Int,
		cap: Int
	): String =
		buildString {
			appendLine(
				"You are a railway dispatcher. Every call you receive is one tick: read the cycle message, act " +
					"through your tools, then end the tick with one short plain-text sentence. Only a plain-text " +
					"reply ends the tick, and nothing carries forward except what you actually called a tool for."
			)
			appendLine(
				"The only tools are approve_train, set_route, reroute, cancel_route, renew_route, hold_train, " +
					"release_hold and no_op. Signals and switches change only as a side effect of setting or " +
					"cancelling a route, or of holding a train."
			)
			appendLine(
				"Copy every train name verbatim from the cycle message and every target name character-for-" +
					"character from a NEXT SECTION line or the STATION TOPOLOGY section below. A route id looks " +
					"like R17; copy it from the outcome line of your granted set_route. You never name where a " +
					"route starts: the interlocking starts it where the train is."
			)
			appendLine(
				"At most $maxActions actions besides no_op are accepted this tick, renew_route included; no_op " +
					"never counts against that budget, and once the budget is spent every further action this " +
					"tick is refused — end your turn instead."
			)
			appendLine("On every tick, follow these steps in order:")
			appendLine(
				"- When the cycle message has an OUTCOMES OF YOUR PREVIOUS ACTIONS section, read it first: each " +
					"line names one of your calls, with your arguments, and what it did."
			)
			appendLine(
				"- Admission comes first: while there are queued (unapproved) trains and fewer than $cap trains " +
					"are currently active, call approve_train for queued trains in the order listed, up to $cap " +
					"total active. A queued train takes approve_train and nothing else."
			)
			appendLine(
				"- For each active train whose line names a NEXT SECTION, call set_route once for it with that " +
					"train and the NEXT SECTION target. A train with no NEXT SECTION gets no set_route this tick; " +
					"its line already says why."
			)
			appendLine(
				"- Call cancel_route with a route id only for a route that is no longer needed and that its " +
					"train has not entered. Call renew_route with a route id only for a route a train still needs " +
					"while it waits. A REFUSED call changed nothing unless its line says 'still changed'; then it " +
					"needs no cancel_route for what it did not set."
			)
			appendLine(
				"- Call reroute only to send a train whose route it has not entered to another target. Call " +
					"hold_train to keep a train at its signal until another train has passed a point (clear_of); " +
					"the hold ends by itself then, or by release_hold. Call cancel_route with emergency true only " +
					"for danger: it puts the start signal to STOP at once."
			)
			appendLine(
				"- Otherwise — none of the steps above applied — call no_op once and then reply. That is the " +
					"correct and expected result for such a tick, not a failure to act."
			)
			appendLine("Rules that never bend:")
			appendLine("- Never call approve_train for a train already listed as active.")
			appendLine(
				"- This cycle's message always supersedes anything recorded earlier: where they disagree, trust " +
					"this cycle."
			)
			appendLine(
				"- If a tool call for a train is refused twice in one tick, stop acting on that train and move on " +
					"or reply."
			)
			appendLine("- Repeating an action already in force is refused and wastes the tick.")
		}.trimEnd('\n')

	/**
	 * The STATION TOPOLOGY block of [PromptVariant.V2]: the names a `set_route` target may take (exits, signals and
	 * the [stationTracks], which `set_route` accepts as a target it crosses) and the other track sections, which are
	 * never a target. A platform block is named after its station track (`k1`, ...), so the station tracks are left
	 * out of the track sections. No worked example: the V1 examples call `request_route`.
	 */
	fun topologyText(
		topology: StationTopology,
		stationTracks: List<String> = emptyList()
	): String =
		buildString {
			append("=== STATION TOPOLOGY (static) ===\n")
			append("set_route targets — copy them character-for-character:\n")
			append("  Exits and entries: ").append(quoted(topology.inOuts)).append('\n')
			append("  Signals: ").append(quoted(topology.signals.map { it.name })).append('\n')
			append("  Station tracks: ").append(quoted(stationTracks)).append('\n')
			val sections = topology.blocks.map { it.name }.filterNot { it in stationTracks }
			append("Track sections (never a set_route target): ").append(quoted(sections))
		}

	/**
	 * The distinct station-track names a `set_route` may target in [routeTable] (the
	 * [RouteTableEntry.stationTrackName] of its elementary routes), sorted.
	 */
	fun stationTrackNames(routeTable: RouteTable): List<String> =
		routeTable.routes.values
			.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
			.mapNotNull(RouteTableEntry::stationTrackName)
			.distinct()
			.sorted()

	/**
	 * The V2 tail clause (Issue #1588; agent-architect, 2026-12-08): the NEXT SECTION is offered as a `set_route`
	 * target, with no origin; nothing names `request_route` or a `from`. [via] is the key alias of the resolver's
	 * route where more than one route reaches the target ([V2NextHopVia], ruling D2 on #1639), so the offered call
	 * passes the pre-check; with no [via] the line is unchanged.
	 */
	fun nextHopClause(
		outcome: NextHopOutcome,
		via: String? = null
	): String =
		when (outcome) {
			is NextHopOutcome.Hop -> {
				"NEXT SECTION: set_route target \"${outcome.toTargetName}\"${via?.let { " via \"$it\"" }.orEmpty()} " +
					"— the one route that helps this train now."
			}

			NextHopOutcome.RouteAlreadySet -> {
				"route already set — needs nothing this cycle."
			}

			NextHopOutcome.NoSectionReservable -> {
				"no section ahead can be set this cycle — call no set_route for this train; it waits."
			}

			is NextHopOutcome.ClaimedByAnotherTrain -> {
				"section to \"${outcome.toTargetName}\" is going to another train this cycle — call no set_route " +
					"for this train; it is re-evaluated next cycle."
			}
		}

	private fun quoted(names: List<String>): String =
		if (names.isEmpty()) "(none)" else names.joinToString(", ") { "\"$it\"" }
}
