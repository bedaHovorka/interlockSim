/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents.tools

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.NextSectionTargets
import cz.vutbr.fit.interlockSim.dispatcher.RejectionCode
import cz.vutbr.fit.interlockSim.dispatcher.RouteScope
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameter
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameterType
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.StationTopologySerializer
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission
import cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission.LegalOrigins
import cz.vutbr.fit.interlockSim.sim.standingAtSignalName
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * Actuator tool exposing end-to-end route reservation to Koog agents.
 *
 * Request a route reservation from one endpoint to another for a named train.
 *
 * ## Threading contract
 *
 * `execute()` runs on the agent driver thread. It emits [DispatchAction.RequestRoute] to the
 * active [sinkHolder] (fire-and-forget). In production the agent factory installs a sink that
 * converts every emitted action to a [cz.vutbr.fit.interlockSim.command.HighLevelCommand] and posts
 * it to the arm's hand-off ([cz.vutbr.fit.interlockSim.dispatcher.DecisionPoster]) for the kDisco
 * thread — [cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier]'s
 * [cz.vutbr.fit.interlockSim.dispatcher.ApplyFailureCode] checks are the gates there. Nothing validates
 * the emission through [cz.vutbr.fit.interlockSim.dispatcher.ActionValidator] on the way (the reference
 * loop that did was removed by Issue #1620); this tool's own in-turn checks below are the pre-emission gate.
 *
 * ## Endpoint-name validation
 *
 * A live run showed the LLM occasionally hallucinating a plausible-looking endpoint name
 * (e.g. `"kA"`/`"kB"`) instead of copying one from the topology in its system prompt. [execute]
 * validates [fromEndpointName]/[toEndpointName] against [validEndpointNames] synchronously and
 * returns a [ToolResult.Error] naming the valid options when either is unrecognized, so the model
 * gets in-turn feedback and can retry with a real name instead of silently losing the decision.
 *
 * ## Train-name validation
 *
 * Endpoint names were validated from the start; `trainName` was not, and that asymmetry proved
 * expensive. A live run had the model copy the literal placeholder train name out of a worked
 * example in its own system prompt; the request passed straight through to `reservePath`, which
 * reserved real blocks for a train that does not exist. Nothing releases such a reservation — no
 * `Train` bears the name, so the tail-clearing release never fires, `ShuntingLoop` has no orphan
 * sweeper, and [CancelRouteTool] rejects the id for the very reason it is bogus — so every later
 * train conflicted on those blocks for the rest of the run.
 *
 * [execute] therefore also validates [trainName] against the union of the **queued** trains
 * ([sensorPort]) and the **active** trains ([perceptionPort]). Both, deliberately: this check
 * guards identity, not admission ordering — the system prompt owns that order ("admission comes
 * first": `approve_train` before any route request) — and the applier lags the port read, so a
 * just-approved train can still read as queued here. Restricting to active trains would reject
 * legitimate requests. Both ports are internal, already injected into
 * [cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory], and are not LLM-facing tools, so
 * the actuator surface stays at four and the SP2c "no new query tool" decision holds.
 *
 * @param sinkHolder Shared sink holder for this agent instance; [DispatchAction.RequestRoute]
 *   is emitted to the active sink on successful execution.
 * @param validEndpointNames The exact set of InOut and Signal names this network recognizes
 *   (from [cz.vutbr.fit.interlockSim.dispatcher.agents.StationTopology], captured once at agent
 *   construction — topology is static and never changes during a run).
 * @param perceptionPort Optional off-thread-safe perception port supplying currently active
 *   trains for the [trainName] pre-check; `null` skips the pre-check.
 * @param sensorPort Optional dispatch-loop sensor port supplying trains queued for admission for
 *   the [trainName] pre-check and the block inputs for the next-section check below; `null` skips
 *   both.
 * ## Direction validation (the backwards-route defect)
 *
 * A live `exampleGui shuntingLoopAI 333` run had the model request the **reverse** of every
 * train's timetable: Train #1 runs `B → A` and got `A → B`, Train #2 runs `A → B` and got
 * `B → A`. Nothing on this path checked it, so `reservePath` reserved all seven blocks of
 * `vyhybna.xml` from the wrong end; the train, standing at its real entry point, could then never
 * find a free path because it owned every block itself, and only moved once the
 * `OrphanReservationSweeper` cancelled its own reservation 60 simulated seconds later. No train
 * completed a journey in 333 s.
 *
 * [cz.vutbr.fit.interlockSim.dispatcher.ActionValidator] already encodes this rule as
 * [RejectionCode.TARGET_NOT_TRAIN_DESTINATION], but no live tool emission reaches it (its only caller, the
 * reference loop, never ran in production and was removed by Issue #1620). [execute] therefore applies the
 * check here, on the live path: a [toEndpointName] that names an **InOut** other than the train's
 * declared destination is rejected.
 *
 * ## Next-section validation for Signal targets (Issue #1378)
 *
 * A Signal target is a section hop, which this tool's own description recommends, and it says
 * nothing about where the train finishes — the destination rule above therefore does not apply to
 * it. Instead it must lie **one section ahead** of the train, and [execute] refuses a target that
 * is not, with [RejectionCode.TARGET_NOT_NEXT_SECTION] and a reply naming the train's NEXT
 * SECTION. Since Issue #1461 a listed target that does not lead toward the train's own exit is
 * refused too while the NEXT SECTION pick does (`TARGET_NOT_TOWARD_OWN_EXIT`, same reply; no legacy
 * code, recorded through [ToolResult.Error.denial]). The rule is [NextSectionTargets], shared with
 * [cz.vutbr.fit.interlockSim.dispatcher.ActionValidator]; the behind-the-train Praha stall it
 * closes and the exact inertness contract are told once in [NextSectionTargets]'s KDoc, and the
 * block inputs come from [sensorPort].
 *
 * @param blockIds Static Block IDs of this network, used only to classify a rejected endpoint as
 *   [RejectionCode.ENDPOINT_IS_BLOCK_ID] rather than [RejectionCode.UNKNOWN_ENDPOINT]. Static
 *   topology, so it is correct from the first cycle — unlike the live snapshot, which carries no
 *   blocks until the simulation has captured one. Empty disables only the finer classification,
 *   never the rejection itself.
 * @param inOutNames Static InOut names of this network (`StationTopology.inOuts`), used to tell an
 *   end-to-end target apart from a section hop in the direction check, and to enforce the
 *   queued-train origin rule below. Empty disables both checks entirely — without it, every Signal
 *   target would look like a wrong destination and every origin like a Signal.
 *
 * ## Origin validation for queued trains
 *
 * The other half of the same live defect: once the direction was corrected, the model asked for a
 * correctly *directed* route in the wrong *place* — an origin the train could not reach. For a
 * train that has not been admitted yet the answer is unambiguous: it stands at its entry InOut and
 * nowhere else, so a Signal origin is always wrong. See [queuedOriginError], including why the rule
 * is "an InOut" rather than "the entry InOut". The kernel's footprint-aware check covers only
 * trains already on the network; the layer split is the table at
 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.NonContiguousStart]
 * (ruling D8).
 *
 */
class RequestRouteTool(
	private val sinkHolder: SinkHolder,
	private val validEndpointNames: Set<String>,
	private val perceptionPort: NetworkPerceptionPort? = null,
	private val sensorPort: DispatchLoopSensorPort? = null,
	private val blockIds: Set<String> = emptySet(),
	private val inOutNames: Set<String> = emptySet()
) : DomainTool {
	companion object {
		private val logger = KotlinLogging.logger {}
	}

	override val name: String = "request_route"

	/**
	 * The `, such as "<block>"` clause of the two endpoint descriptions, naming one of this network's
	 * own Block IDs — the one [StationTopologySerializer.confusableBlockExample] picks for the STATION
	 * TOPOLOGY warning, so both name the same block. Empty when [blockIds] is empty. Before Issue #1155
	 * both descriptions carried vyhybna's literal `"kA"` on every station.
	 */
	private val blockIdExample: String =
		StationTopologySerializer
			.confusableBlockExample(inOutNames, blockIds, validEndpointNames)
			?.let { ", such as \"${it.block}\"" }
			.orEmpty()

	override val description: String =
		"Request the interlocking to find and atomically reserve a free path for a named train, between " +
			"any two endpoints from the InOuts or Signals lists. Reserve ONE section at a time: at least " +
			"one endpoint must be a Signal. A route from one InOut to another spans the whole station, " +
			"holds every block in between, and is refused — unless this network has no Signals, in which " +
			"case a full span is the only expressible route. Fire-and-forget: returns once the request " +
			"is emitted; the reservation outcome shows up in the next cycle's message."

	override val parameters: List<DomainToolParameter> =
		listOf(
			DomainToolParameter(
				name = "trainName",
				description =
					"Identifier of the train that will use the reserved route, copied verbatim from the " +
						"queued or active train list in this cycle's message (non-blank). Never invent " +
						"an id and never copy one out of an example.",
				type = DomainToolParameterType.String,
				required = true
			),
			DomainToolParameter(
				name = "fromEndpointName",
				description =
					"Where the train starts FROM — the end it is standing at now, NOT where it is going. " +
						"For a queued train this is the opposite end from the destination shown after " +
						"\"->\" in its train-list row; for a train already moving it is the signal ahead " +
						"of it. Exact name, copied verbatim from the InOuts or " +
						"Signals list in the STATION TOPOLOGY section of your system prompt. Do not " +
						"abbreviate, translate, or invent a name — if the name you want isn't listed " +
						"there, do not call this tool. Do NOT pass a Block ID (e.g. a name from the " +
						"Blocks list$blockIdExample) — a Block ID names a piece of track, not an endpoint.",
				type = DomainToolParameterType.String,
				required = true
			),
			DomainToolParameter(
				name = "toEndpointName",
				description =
					"Where the train is going TO. An InOut is a legal target only for the FINAL section " +
						"that reaches the train's destination — the name printed after \"->\" in its row of " +
						"the train list — and the origin must then be a Signal, not an InOut; any other " +
						"InOut target is rejected as the wrong destination, and one InOut to another is " +
						"refused outright. For every other section the target is a Signal on the way there. " +
						"Never pass the end the train is departing from: that reserves the line against " +
						"the train itself. Exact name, copied verbatim from the InOuts or Signals list in " +
						"the STATION TOPOLOGY section of your system prompt. Do not abbreviate, translate, " +
						"or invent a name — if the name you want isn't listed there, do not call this " +
						"tool. Do NOT pass a Block ID (e.g. a name from the Blocks list$blockIdExample) — " +
						"a Block ID names a piece of track, not an endpoint.",
				type = DomainToolParameterType.String,
				required = true
			)
		)

	override suspend fun execute(args: Map<String, Any?>): ToolResult {
		val trainName =
			args.stringParam("trainName")
				?: return ToolResult.Error(
					"trainName parameter is required and must be a non-blank string",
					rejection = RejectionCode.BLANK_ARGUMENT
				)
		val fromEndpointName =
			args.stringParam("fromEndpointName")
				?: return ToolResult.Error(
					"fromEndpointName parameter is required and must be a non-blank string",
					rejection = RejectionCode.BLANK_ARGUMENT
				)
		val toEndpointName =
			args.stringParam("toEndpointName")
				?: return ToolResult.Error(
					"toEndpointName parameter is required and must be a non-blank string",
					rejection = RejectionCode.BLANK_ARGUMENT
				)

		if (fromEndpointName !in validEndpointNames) {
			return ToolResult.Error(
				"Unknown fromEndpointName '$fromEndpointName' — valid names are: " +
					validEndpointNames.sorted().joinToString(", "),
				rejection = classifyBadEndpoint(fromEndpointName)
			)
		}
		if (toEndpointName !in validEndpointNames) {
			return ToolResult.Error(
				"Unknown toEndpointName '$toEndpointName' — valid names are: " +
					validEndpointNames.sorted().joinToString(", "),
				rejection = classifyBadEndpoint(toEndpointName)
			)
		}
		// Emit the canonical id, never the raw argument — see resolveTrainId for why the bare
		// ordinal ("1" for "Train #1") has to be accepted at all.
		val resolvedTrainName =
			knownTrainIds()?.let { known ->
				resolveTrainId(trainName, known)
					?: return ToolResult.Error(
						"Unknown trainName '$trainName' — routes can only be requested for a train that is " +
							"queued or active. Those trains are: " +
							known.sorted().joinToString(", ").ifEmpty { "(no trains queued or active)" },
						rejection = RejectionCode.UNKNOWN_TRAIN
					)
			} ?: trainName

		// Runs after train resolution so an unresolvable name is still reported as UNKNOWN_TRAIN
		// (identity before shape), but ahead of the destination block below, which is skipped
		// whenever the destination is unknown — a full span must be refused either way.
		fullSpanError(fromEndpointName, toEndpointName)?.let { return it }

		declaredDestinationOf(resolvedTrainName)?.let { destination ->
			// A train cannot set out FROM the place it is trying to reach. This holds whatever the
			// target is, so unlike the destination check below it also catches the section-route
			// form of the same mistake — the shape the model actually produced once the end-to-end
			// form was rejected (`from=A, to=doA1` for a train running B → A).
			if (fromEndpointName == destination) {
				return ToolResult.Error(
					"Train '$resolvedTrainName' is travelling TO '$destination', so it cannot start " +
						"FROM '$destination'. fromEndpointName is where the train is now — the opposite " +
						"end of the station, or a signal it is standing at — not where it is headed.",
					rejection = RejectionCode.ORIGIN_NOT_AT_TRAIN_POSITION
				)
			}
			if (toEndpointName in inOutNames && toEndpointName != destination) {
				return ToolResult.Error(
					"Train '$resolvedTrainName' runs to '$destination', not to '$toEndpointName'. " +
						"A route to the opposite end of the station sends it the wrong way and reserves the " +
						"whole line against itself. Request a section route whose toEndpointName is a " +
						"Signal on the way to '$destination'.",
					rejection = RejectionCode.TARGET_NOT_TRAIN_DESTINATION
				)
			}
		}

		// One origin rule, shared with ActionValidator (Issue #1414): queued, approved-but-not-entered
		// and standing-at-signal trains each have legal origins; a moving train's signal ahead changes
		// under the dispatcher's feet, so requiring a match there would reject legitimate look-ahead
		// requests — the rule names none and the kernel's contiguity guard governs.
		originError(resolvedTrainName, fromEndpointName)?.let { return it }

		nextSectionError(resolvedTrainName, fromEndpointName, toEndpointName)?.let { return it }

		// A Signal target (not an InOut) is a section hop toward the destination, not the
		// end-to-end route -- the hop scope the removed `RuleBasedEmissionStrategy` used, so ActionValidator, if ever
		// wired onto the live path, does not reject these as TARGET_NOT_TRAIN_DESTINATION.
		val scope = if (toEndpointName in inOutNames) RouteScope.EndToEnd else RouteScope.Section
		val action = DispatchAction.RequestRoute(resolvedTrainName, fromEndpointName, toEndpointName, scope)
		logger.debug {
			"RequestRouteTool.execute: emitting action trainName=$resolvedTrainName (raw='$trainName'), " +
				"from=$fromEndpointName, to=$toEndpointName"
		}
		emitOrRejectForCap(sinkHolder, action)?.let { return it }
		return ToolResult.Success(
			"emitted request_route train=$resolvedTrainName from=$fromEndpointName to=$toEndpointName"
		)
	}

	/**
	 * The InOut this train is timetabled to reach, or `null` when it cannot be determined here.
	 *
	 * Both lists are consulted, and both are needed. The queued list
	 * ([cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation]) covers a train that has not been
	 * admitted yet; the snapshot's active list covers the far more common case, because the
	 * intended call order is `approve_train` **then** `request_route` — by which point the train
	 * has left the queue. A first attempt that consulted only the queue was silently skipped for
	 * exactly the call that exposed the defect.
	 *
	 * The destination is read from [cz.vutbr.fit.interlockSim.ports.SimulationSnapshot], not from
	 * `perceptionPort.trainPerception()`: `snapshot()` is the only off-thread-safe member of that
	 * port (it returns a `@Volatile` reference to the last sim-thread capture), and this tool runs
	 * on the agent driver thread. `trainPerception()` walks live `Train` objects and would be a
	 * cross-thread read of simulation state.
	 */
	private fun declaredDestinationOf(trainId: String): String? {
		val queued =
			sensorPort
				?.getQueuedTrains()
				?.firstOrNull { it.trainId == trainId }
				?.destinationInOutName
		return (queued ?: activePerceptionOf(trainId)?.destinationInOutName)?.takeIf { it.isNotBlank() }
	}

	/**
	 * Refuses a Signal target that is not one section ahead of the train (Issue #1378), or that does
	 * not lead toward the train's own exit while its NEXT SECTION pick does (Issue #1461) — see
	 * [NextSectionTargets] for the rule ([RouteRequestAdmission.admits]) and its text, and
	 * [RejectionCode.TARGET_NOT_NEXT_SECTION] / `DenialCode.TARGET_NOT_TOWARD_OWN_EXIT` for the codes.
	 * The destination refusal reuses the pick-branch reply byte for byte (ADR §2.7 amendment).
	 *
	 * The planned dwell (`TRAIN_DWELLING`, Issue #1590) comes first, before the InOut bypass below: a
	 * dwelling train must not get its own exit InOut reserved ahead of its track, and the #944
	 * destination rule passes for exactly that request. The rule itself never sees an InOut target.
	 *
	 * Reads the block inputs from one [DispatchLoopSensorPort.snapshot] call, so all inputs come from
	 * the same tick. Inert when [inOutNames] is empty (every target would look like a Signal), when
	 * [toEndpointName] is an InOut (the #944 destination rule above governs those), and when no
	 * [sensorPort] is wired.
	 */
	private fun nextSectionError(
		trainId: String,
		fromEndpointName: String,
		toEndpointName: String
	): ToolResult.Error? {
		val snapshot = sensorPort?.snapshot() ?: return null
		NextSectionTargets
			.dwellingDenial(snapshot.innerBlockInputs, snapshot.outerBlockInputs, trainId, fromEndpointName, toEndpointName)
			?.let { return denialError(it) }
		if (inOutNames.isEmpty() || toEndpointName in inOutNames) return null
		NextSectionTargets
			.refusalDenial(snapshot.innerBlockInputs, snapshot.outerBlockInputs, trainId, fromEndpointName, toEndpointName)
			?.let { return denialError(it) }
		return null
	}

	/**
	 * The typed denial as one tool error, its legacy rejection code kept beside it: `TARGET_NOT_NEXT_SECTION`
	 * keeps its legacy code, and so does `TRAIN_DWELLING` (Issue #1590, schema 25); `TARGET_NOT_TOWARD_OWN_EXIT`
	 * has none and is recorded through the typed denial only (Issue #1461).
	 */
	private fun denialError(denial: Denial.Plain) =
		ToolResult.Error(denial.detail, rejection = RejectionCode.of(denial.code), denial = denial)

	/**
	 * Refuses a route whose two endpoints are both InOuts — a reservation spanning the station from
	 * entry to exit (Issue #936).
	 *
	 * ## Why this is checked outside the destination-dependent block
	 *
	 * The shape is illegal regardless of which train asked, so it does not belong inside the
	 * `declaredDestinationOf(...)` block that guards the other endpoint rules: that block is skipped
	 * whenever the destination is unknown (no ports wired, or a train that is neither queued nor
	 * active), and a full-span reservation is exactly as damaging in that case. It is therefore run
	 * after train resolution (so an unresolvable name is still reported as UNKNOWN_TRAIN — identity
	 * before shape) but before that block. See [RejectionCode.ROUTE_SPANS_ENTRY_TO_EXIT] for what a
	 * granted one does to the registry.
	 *
	 * ## Why "both endpoints are InOuts" rather than "not the last hop"
	 *
	 * The narrower rule — allow an InOut target only when the train is standing at the signal
	 * immediately before it — is not expressible here: this tool holds endpoint *names*, not
	 * topology, so it cannot tell that `zB` neighbours `B`. The both-InOut test needs no adjacency
	 * and still separates the two cases cleanly, because a legal entry route runs InOut→Signal and a
	 * legal exit route runs Signal→InOut. Only the whole-station span has an InOut at each end.
	 *
	 * Inert when [inOutNames] is empty (no topology wired — same convention as [queuedOriginError])
	 * and when the network has no Signals at all, since a full span is then the only route anyone
	 * could express.
	 */
	private fun fullSpanError(
		fromEndpointName: String,
		toEndpointName: String
	): ToolResult.Error? {
		if (inOutNames.isEmpty()) return null
		if (validEndpointNames.size <= inOutNames.size) return null
		if (fromEndpointName !in inOutNames || toEndpointName !in inOutNames) return null
		val signals = (validEndpointNames - inOutNames).sorted()
		return ToolResult.Error(
			"A route may not run from one end of the station to the other: '$fromEndpointName' and " +
				"'$toEndpointName' are both entry/exit points, so reserving between them holds every " +
				"block in the station against every other train. Reserve one section at a time: set " +
				"toEndpointName to a Signal between them — " +
				signals.joinToString(" or ") { "'$it'" } +
				". The train reaches '$toEndpointName' on a later request whose fromEndpointName is " +
				"the last Signal before it.",
			rejection = RejectionCode.ROUTE_SPANS_ENTRY_TO_EXIT
		)
	}

	/**
	 * Rejects a route for a **queued** train that does not start at an entry point.
	 *
	 * A train still waiting for admission is physically nowhere in the network, so the only
	 * origin it can possibly use is the InOut it is queued at. A route reserved from a Signal in
	 * the middle of the station locks track the train cannot reach: it never occupies those
	 * blocks, so it never releases them, and every other train is held out until the orphan
	 * sweeper reclaims the reservation — the "correctly directed, wrongly placed" half of that
	 * stall.
	 *
	 * ## V1 frozen behaviour (ADR §2.7 amendment)
	 *
	 * Since Issue #1415 [cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation.entryInOutName] carries
	 * the queuing InOut, and [RouteRequestAdmission.legalOriginsOf] narrows the rule to it. This V1
	 * tool still answers exactly as before: on a two-InOut network such as `vyhybna.xml` the entry is
	 * the one InOut that is not the destination (a request FROM the destination is refused earlier),
	 * so the narrowed rule accepts the same origin and the reply still names the InOuts other than the
	 * destination; on a larger network every route for a queued train is refused
	 * ([ambiguousEntryError], Issue #1155), ahead of the rule. `RequestRouteToolV1QueuedOriginFrozenTest`
	 * pins both. The entry reaches V2 `set_route` through the rule (#1480). This is
	 * the only guard for a queued train (its footprint is empty, so the kernel's contiguity check
	 * passes vacuously); see the table at
	 * [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult.NonContiguousStart]
	 * (ruling D8).
	 *
	 * Reached only for a [LegalOrigins.AtInOut] rule, which [RouteRequestAdmission.legalOriginsOf]
	 * returns for a queued train that is not active yet, and never when [inOutNames] is empty —
	 * without it every origin would look like a Signal. A queued train that is also active is
	 * judged by its live perception instead.
	 */
	private fun queuedOriginError(
		trainId: String,
		fromEndpointName: String,
		rule: LegalOrigins.AtInOut
	): ToolResult.Error? {
		val destination = declaredDestinationOf(trainId)
		val candidateOrigins = inOutNames.filter { it != destination }.sorted()
		// More than two InOuts: the entry is not pinned. `inOutNames.size > 2` is the deciding
		// condition — it already implies `candidateOrigins.size > 1` (candidates >= size - 1 >= 2),
		// and the second conjunct is kept purely defensively. Two InOuts (vyhybna) keep the rule
		// below unchanged, including when the destination is unknown.
		if (inOutNames.size > 2 && candidateOrigins.size > 1) return ambiguousEntryError(trainId)
		if (rule.accepts(fromEndpointName)) return null
		val legalOrigins = if (candidateOrigins.isEmpty()) inOutNames.sorted() else candidateOrigins
		return ToolResult.Error(
			"Train '$trainId' has not entered the network yet, so its route must start at its entry " +
				"point — an InOut, not signal '$fromEndpointName'. Use fromEndpointName=" +
				legalOrigins.joinToString(" or ") { "'$it'" } +
				". A route reserved elsewhere locks track this train cannot reach and releases nobody. " +
				"Do not retry with the same origin.",
			rejection = RejectionCode.ORIGIN_NOT_AT_TRAIN_POSITION
		)
	}

	/** The refusal for an approved train that has not entered yet; the rule is in [originError]. */
	private fun notYetEnteredOriginError(
		trainId: String,
		fromEndpointName: String,
		entry: String,
		legalOrigins: List<String>
	): ToolResult.Error =
		ToolResult.Error(
			"Train '$trainId' is approved but has not entered the network yet; it enters at '$entry'. " +
				"Its route must start at " + legalOrigins.joinToString(" or ") { "'$it'" } +
				", not at '$fromEndpointName'. A route reserved elsewhere locks track this train cannot " +
				"reach and blocks its own entry. Do not retry with the same origin.",
			rejection = RejectionCode.ORIGIN_NOT_AT_TRAIN_POSITION
		)

	/**
	 * Rejects a route for a train standing still at [signal] unless it starts there.
	 *
	 * "Stopped" is `velocity == 0.0` ([standingAtSignalName]), the observable form of the
	 * `TrainPhase.HELD`/`DWELLING` condition. A train at a stand in front of a signal is waiting for
	 * precisely one route — the one starting at that signal — so any other origin is a dispatcher
	 * error, and a costly one: the reservation succeeds, holds blocks, and releases nobody until the
	 * orphan sweeper reclaims it 60 simulated seconds later.
	 */
	private fun standingAtSignalError(
		trainId: String,
		fromEndpointName: String,
		signal: String
	): ToolResult.Error =
		ToolResult.Error(
			"Train '$trainId' is standing at signal '$signal', so its route must " +
				"start there: fromEndpointName must be '$signal', not '$fromEndpointName'. " +
				"A route reserved somewhere else does not release this train. Do not send another " +
				"origin of your own. Use exactly the from/to pair printed on this train's NEXT " +
				"SECTION line, or make no route request for this train this tick.",
			rejection = RejectionCode.ORIGIN_NOT_AT_TRAIN_POSITION
		)

	/**
	 * The origin check: [RouteRequestAdmission.legalOriginsOf] over the last captured snapshot, the
	 * rule `ActionValidator` applies too (Issue #1414), worded per case.
	 *
	 * The snapshot is read from `perceptionPort.snapshot()`, the only off-thread-safe member of that
	 * port; without a perception port the [SimulationSnapshot.EMPTY] snapshot leaves only the queued
	 * rule, which needs [sensorPort]. Inert when no rule applies (a moving train).
	 *
	 * An approved train that has not entered yet ([LegalOrigins.AtEntry]) may start only at its
	 * timetable entry InOut or at the signal its entry route already reaches. Before this rule any
	 * origin was granted in that window: the #1301 A/B campaign (2026-11-20) measured it — in 8 of
	 * 10 `vyhybna` REVISED_STRUCTURAL runs the model reserved the worked example's `zA -> doB1` for
	 * a train waiting at `B`, and `B`'s own entry route was then refused as non-contiguous with that
	 * reservation every 2 simulated seconds for about 62 s, until the reservation expired. Once its
	 * entry route reaches a signal and the train stands there ([LegalOrigins.AtSignal] with an
	 * `entryInOut`), only that signal is legal; an origin that is neither is still worded as the
	 * not-yet-entered refusal, the entry InOut itself as the standing refusal. A train approved but
	 * not yet present in the snapshot is in neither list [knownTrainIds] reads; the call fails closed
	 * as UNKNOWN_TRAIN there, so no wrong reservation can be granted in that window.
	 */
	private fun originError(
		trainId: String,
		fromEndpointName: String
	): ToolResult.Error? {
		val queued = sensorPort?.getQueuedTrains()?.firstOrNull { it.trainId == trainId }
		val snapshot = perceptionPort?.snapshot() ?: SimulationSnapshot.EMPTY
		val rule = RouteRequestAdmission.legalOriginsOf(snapshot, trainId, queued, inOutNames) ?: return null
		return when (rule) {
			is LegalOrigins.AtInOut -> {
				queuedOriginError(trainId, fromEndpointName, rule)
			}

			is LegalOrigins.AtEntry -> {
				if (rule.accepts(fromEndpointName)) {
					null
				} else {
					notYetEnteredOriginError(trainId, fromEndpointName, rule.entryInOut, rule.names.toList())
				}
			}

			is LegalOrigins.AtSignal -> {
				val entry = rule.entryInOut
				when {
					rule.accepts(fromEndpointName) -> {
						null
					}

					entry != null && fromEndpointName != entry -> {
						notYetEnteredOriginError(trainId, fromEndpointName, entry, listOf(entry, rule.signal))
					}

					else -> {
						standingAtSignalError(trainId, fromEndpointName, rule.signal)
					}
				}
			}
		}
	}

	/**
	 * Refuses any route for a queued train at a station with more than two InOuts (Issue #1155).
	 *
	 * V1 frozen behaviour (ADR §2.7 amendment): the entry is known since #1415
	 * ([cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation.entryInOutName]) and reaches V2
	 * `set_route` through [RouteRequestAdmission.legalOriginsOf]; this V1 reply, its text and its code
	 * stay as they are. The original reason, for the record:
	 * "An InOut other than the destination" pins the entry only on a two-InOut station. With more
	 * InOuts (Červený Újezd has four) a route from the wrong one is accepted, the train later enters
	 * at its real InOut holding blocks elsewhere, and its own path setup fails as non-contiguous —
	 * the cause of all 6 early terminations in the #1276 Červený Újezd baseline. The cycle message
	 * already tells the model a queued train "needs approve_train only"; its first route is offered
	 * on its NEXT SECTION line once it runs, so refusing here loses nothing.
	 */
	private fun ambiguousEntryError(trainId: String): ToolResult.Error =
		ToolResult.Error(
			"Train '$trainId' has not entered the network yet and this station has several entry " +
				"points, so no route can be placed for it now. Call approve_train for it; its first " +
				"route is named on its NEXT SECTION line once it is running. Do not retry this request.",
			rejection = RejectionCode.TRAIN_NOT_ADMITTED
		)

	/**
	 * This train's last captured first-person perception, or `null` if it is not active.
	 *
	 * Read from [cz.vutbr.fit.interlockSim.ports.SimulationSnapshot.trainPerceptions] rather than
	 * `perceptionPort.trainPerception()`: `snapshot()` is the only off-thread-safe member of that
	 * port (it returns a `@Volatile` reference to the last sim-thread capture) and this tool runs
	 * on the agent driver thread, whereas `trainPerception()` walks live `Train` objects.
	 */
	private fun activePerceptionOf(trainId: String): TrainPerceptionReading? =
		perceptionPort?.snapshot()?.trainPerception(trainId)

	/**
	 * Every train name the model may legitimately pass this cycle: those queued for admission plus
	 * those already running. Returns `null` when neither port is wired, which disables the
	 * [trainName] pre-check entirely rather than validating against a misleadingly partial set —
	 * with only one port present the union would be incomplete, and rejecting a real train is worse
	 * than accepting anything.
	 */
	private fun knownTrainIds(): Set<String>? {
		if (perceptionPort == null || sensorPort == null) return null
		val active = perceptionPort.snapshot().trainPositions.map { it.trainId }
		val queued = sensorPort.getQueuedTrains().map { it.trainId }
		return (active + queued).toSet()
	}

	/**
	 * Classifies a rejected endpoint name: a real Block ID passed where an endpoint was expected, or
	 * a name that exists nowhere in the network.
	 *
	 * The two say different things and must not be counted together. `vyhybna.xml` names its blocks
	 * `k1`/`kA`/`kB` and its InOuts `A`/`B`, and one live run produced 48 rejected calls naming
	 * block `k1` — a model that has read the topology and picked the wrong list from it. A wholly
	 * invented name is a different failure, addressed by different prompt work. Folding both into
	 * `UNKNOWN_ENDPOINT` would hide the distinction this tool exists to draw.
	 *
	 * Falls back to [RejectionCode.UNKNOWN_ENDPOINT] when no perception port is wired: without the
	 * block list the distinction cannot be drawn, and the weaker classification is honest.
	 */
	private fun classifyBadEndpoint(name: String): RejectionCode {
		if (name in blockIds) return RejectionCode.ENDPOINT_IS_BLOCK_ID
		// Fallback for callers that supply no static block list: the live snapshot carries the same
		// ids once the simulation has captured one. Static [blockIds] is preferred because it is
		// available from the very first cycle, before any capture has happened.
		val isLiveBlockId = perceptionPort?.snapshot()?.blockOccupancy(name) != null
		return if (isLiveBlockId) RejectionCode.ENDPOINT_IS_BLOCK_ID else RejectionCode.UNKNOWN_ENDPOINT
	}
}
