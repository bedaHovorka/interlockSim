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

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeFeed
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import cz.vutbr.fit.interlockSim.sim.standingAtSignalName

/**
 * The per-cycle user message of the DISPATCHER (the cycle message), moved out of [KoogDispatchAgentImpl] in Issue #1632
 * so the JSON-plan mode ([JsonPlanDispatchAgent]) renders the same message: the history, the outcome lines, the
 * skipped-trains note, the train lists with their NEXT SECTION facts and, on V2, the YOUR ROUTES block. Only the
 * closing line differs between the modes ([closingLine]). The message of [PromptVariant.V2_REAL_CALLS] is the V2
 * message with three edits ([asksForRealToolCalls]).
 *
 * @param cycleHistory see [KoogDispatchAgentImpl]
 * @param outcomeFeed see [KoogDispatchAgentImpl]; drained once per [render] call
 * @param stationCapacity see [KoogDispatchAgentImpl]
 * @param toolSurface which tools the message names: on [ToolSurface.V2] a NEXT SECTION is a `set_route` target
 * @param promptBudget the budgets the dynamic parts are cut to (Issue #1637)
 * @param yourRoutes the V2 YOUR ROUTES block (Issue #1249)
 * @param closingLine the message's last line, closest to generation; the tool-calling mode's by default
 */
class CycleMessageRenderer(
	private val cycleHistory: CycleHistory = CycleHistory(capacity = 0),
	private val outcomeFeed: AppliedOutcomeFeed? = null,
	private val stationCapacity: Int = RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS,
	private val toolSurface: ToolSurface = ToolSurface.DEFAULT,
	private val promptBudget: PromptBudget = PromptBudget(toolSurface),
	private val yourRoutes: YourRoutesBlock = YourRoutesBlock(),
	private val closingLine: String = TOOL_CALLING_CLOSING_LINE,
	/**
	 * What the V2 tools pre-check against (ruling D2 on #1639): on [ToolSurface.V2] a NEXT SECTION whose target more
	 * than one route reaches names the resolver's route as `via` ([V2NextHopVia]); `null` offers no `via`.
	 */
	private val v2Inputs: V2ToolInputs? = null,
	/** Whether to render the message of [PromptVariant.V2_REAL_CALLS] (Issue #1804); on [ToolSurface.V2] only. */
	private val asksForRealToolCalls: Boolean = false
) {
	init {
		require(!asksForRealToolCalls || toolSurface == ToolSurface.V2) {
			"A cycle message that asks for real tool calls exists on ${ToolSurface.V2} only, was $toolSurface"
		}
	}

	companion object {
		/**
		 * The closing line of the tool-calling mode. It replaced the legacy "Then use the tools available to you …
		 * Respond with plain text when finished." boilerplate, which never told the model a tick has a hard end.
		 */
		const val TOOL_CALLING_CLOSING_LINE: String =
			"When your actions for this tick are done, finish with one short plain-text sentence and no further " +
				"tool calls."

		/** The last line of the [PromptVariant.V2_REAL_CALLS] message (Issue #1804). */
		private const val REAL_TOOL_CALLS_LINE: String =
			"A tool call written in the reply text does nothing. Make every call as a real tool call."
	}

	/**
	 * Builds the per-cycle user prompt. The static station topology is already in the system prompt
	 * ([cz.vutbr.fit.interlockSim.dispatcher.agents.StationTopologySerializer]), so only live state
	 * belongs here.
	 *
	 * ## This message is the model's only source of train identity
	 *
	 * The agent used to have perception tools (`queued_trains`, `all_train_positions`, …) and this
	 * prompt could stay minimal and simply point at them. Those tools are gone — the surface is
	 * four actuators ([cz.vutbr.fit.interlockSim.dispatcher.agents.ActuatorToolSurface]) — but the
	 * prompt kept telling the model to "use the perception tools" while reporting active trains as
	 * a bare *count*. The model consequently had no way to name a running train and invented ids (a
	 * live run produced `trainId=4`), and burned its `maxAgentIterations` budget reaching for tools
	 * that do not exist.
	 *
	 * Both lists are therefore rendered in full here. The data needs no new plumbing: queued trains
	 * come from [DispatchObservation.unapprovedTrains] and active ones from
	 * [cz.vutbr.fit.interlockSim.ports.SimulationSnapshot.trainPositions], both already on the
	 * observation. Keep it that way — if a future change needs more live state, add it to the
	 * observation and render it here rather than reintroducing an LLM-facing query tool.
	 *
	 * ## Never render a name the model cannot use as an argument
	 *
	 * The first cut of the active-train list also rendered each train's position as
	 * `front at <frontSectionName>`. [cz.vutbr.fit.interlockSim.ports.TrainPositionReading.frontSectionName]
	 * is a **block** name, and blocks are the one category of name that is never a valid
	 * `request_route` endpoint — so the message was handing the model a forbidden name in the
	 * middle of its live state. A verification run confirmed the obvious outcome: the model reused
	 * those block names as endpoints (48 rejected calls naming block `k1`), and even copied the
	 * literal `"unknown section"` null-fallback string as an endpoint 18 more times — together the
	 * dominant source of bad calls in that run.
	 *
	 * Position is decorative here anyway: none of the four actuator tools accepts a block. The
	 * list is therefore ids only. If position is wanted later, render something the tool surface
	 * can actually consume — the *signal ahead* of the train is both a legal `request_route`
	 * endpoint and what `ActionValidator.ORIGIN_NOT_AT_TRAIN_POSITION` expects — and never a bare
	 * placeholder string that can be copied verbatim.
	 *
	 * ## NEXT SECTION facts
	 *
	 * The kernel rejects a queued train's route when the requested origin is not where the train
	 * actually stands — a "correctly directed, wrongly placed" request. That closes the gate but
	 * does not tell the model where the *right* request is. Each active-train row here now also
	 * renders the one forward route request [NextHopResolver] computes as eligible right now (see
	 * [renderActiveTrainLine]), sourced exclusively from
	 * [DispatchObservation.innerBlockInputs]/[DispatchObservation.outerBlockInputs] and
	 * [cz.vutbr.fit.interlockSim.ports.SimulationSnapshot.trainPerceptions] — never a block id (same
	 * rule as above).
	 *
	 * All active trains' NEXT SECTION facts are resolved together via a single
	 * [NextHopResolver.resolveAll] call, not one [NextHopResolver.resolve] call per train (Issue
	 * #834, SP2c.11, task 8): resolving independently per train let two active trains both be
	 * shown the same target separator this same cycle, a request the interlocking would only ever
	 * grant one of — a wasted `request_route` call whose apply-failure inflated
	 * `applyFailuresByCode` in proportion to how many trains were concurrently active, contaminating
	 * exactly the measurement #834's sweep exists to take. [NextHopResolver.resolveAll] applies the
	 * same same-tick `claimedSeparators` dedup
	 * `RuleBasedDispatcher.checkAllInputs` applies, so this prompt and
	 * the rule-based arm agree about which train gets a given separator this tick on real data
	 * (where a train owns at most one eligible input per tick — see [NextHopResolver]'s KDoc for
	 * that domain invariant and the accepted synthetic-data divergence).
	 */
	fun render(
		observation: DispatchObservation,
		cuts: CyclePromptCuts?
	): String =
		buildString {
			// Lost-in-the-middle: history first, current state last — closest to generation.
			// Empty string when historyN = 0, so the disabled arm renders nothing at all rather
			// than a bare header.
			// Issue #1637: cut to the CYCLE_HISTORY budget from its oldest end.
			append(cycleHistory.renderPromptBlock(promptBudget, cuts))
			// Drain-once - every outcome published since the last drain is removed from the
			// channel by drainSince here, so a re-published (still-empty) channel on the next
			// call renders nothing for it. Placed after history, before current state, per the
			// same lost-in-the-middle ordering above. Renders the empty string when outcomeFeed
			// is unwired or nothing was published (see renderAppliedOutcomesBlock).
			val outcomes = outcomeFeed?.drainSince(0L) ?: emptyList()
			append(renderAppliedOutcomesBlock(outcomes, cuts))
			// Issue #1413: the trains with no accepted route request in the previous cycle although their NEXT SECTION was
			// offered; empty when there are none. A fact and a count, never a cause.
			// Issue #1804: V2_REAL_CALLS leaves it out; each active train still has its own line below, unless the list is cut.
			if (!asksForRealToolCalls) append(cycleHistory.skippedTrainsNote.renderPromptBlock())
			appendLine("Dispatch cycle at simTime=${observation.snapshot.simTime}.")
			// State the active count/cap directly so the admission precondition can be evaluated
			// in one shot — this stateless cycle has no memory of the same check from last time.
			val approvedNow = justApproved(observation, outcomes)
			val queued = observation.unapprovedTrains.map { it.trainId } - approvedNow.toSet()
			val activeCount = observation.approvedTrainCount + approvedNow.size
			// Issue #1805: at the limit no approval can succeed, so V2 asks for none. V1 is frozen.
			val stationFull = toolSurface == ToolSurface.V2 && activeCount >= stationCapacity
			appendLine("Active (approved) trains right now: $activeCount / $stationCapacity")
			// Resolved once for every active train together so the same-tick same-target dedup
			// applies across the whole cycle message — see this method's "NEXT SECTION facts" KDoc.
			val nextHopOutcomes = NextHopResolver.offeredNextHopOutcomes(observation)
			// Ids only — deliberately no position. See "Never render a name the model cannot use"
			// in this method's KDoc: TrainPositionReading.frontSectionName is a *block* name, and
			// rendering it here got it copied straight back as a request_route endpoint. The NEXT
			// SECTION clause added here uses signal/InOut names only — see renderActiveTrainLine.
			val trainsCut =
				appendTrainLists(observation, nextHopOutcomes, approvedNow, queued, stationFull, cuts)
			// Constrains the *data* the model may name, and keeps the switch/signal side-effect
			// rule. It deliberately makes no claim about which tools exist: that belongs in the
			// system prompt (KoogAgentFactory), which is built alongside the tool surface and
			// knows it, whereas this method is generic. An earlier cut asserted "no tool to query
			// state" here and contradicted callers that legitimately supply one — see
			// KoogRealOllamaToolCallingTest's failing-tool harness.
			// Issue #1637: after a train cut the lists are not complete, and the line must not claim they are.
			val nameRule =
				if (trainsCut) {
					"The two lists above are cut to fit the prompt; a train not shown may not be named this cycle. " +
						"Pass a trainId/trainName exactly as written there, never one you inferred."
				} else {
					"The two lists above are the complete set of trains you may name this cycle; pass a " +
						"trainId/trainName exactly as written there, never one you inferred."
				}
			appendLine(
				"$nameRule Switch and signal aspects change as a side effect of requesting and canceling routes — " +
					"there is no tool to set them directly."
			)
			if (queued.isNotEmpty() && !stationFull) appendLine(approveReminder())
			// Issue #1249: the live routes with their expiry clocks, on V2 only (the V1 message stays byte-equal).
			if (toolSurface == ToolSurface.V2) append(yourRoutes.render(observation, promptBudget, cuts))
			// Deliberately the LAST line appended -- closest to generation, and unconditional so
			// it lands after the reminder above too.
			appendLine(closingLine)
			if (asksForRealToolCalls) appendLine(REAL_TOOL_CALLS_LINE)
		}

	/**
	 * The line that asks for the approval of the queued trains. [PromptVariant.V2_REAL_CALLS] names the tool without the
	 * call notation, which a model may copy as text (Issue #1804).
	 */
	private fun approveReminder(): String {
		val approve = if (asksForRealToolCalls) "use the approve_train tool" else "call approve_train(trainId)"
		return "Reminder: a granted route reservation alone does not move a train — " +
			"$approve for each queued train above once you want it to depart."
	}

	/**
	 * The queued trains of [observation] whose approval [outcomes] reports as applied (Issue #1806): the observation
	 * was published before the approval was carried out, so it still lists them as queued. The whole list counts, also
	 * lines the outcome budget cuts. Empty on V1, whose message is frozen.
	 */
	private fun justApproved(
		observation: DispatchObservation,
		outcomes: List<AppliedOutcome>
	): List<String> {
		if (toolSurface != ToolSurface.V2) return emptyList()
		return observation.unapprovedTrains
			.map { it.trainId }
			.filter { train -> outcomes.any { isAppliedApproval(it, train) } }
	}

	private fun isAppliedApproval(
		outcome: AppliedOutcome,
		train: String
	): Boolean {
		val call = CommandOutcomeText.v2CallOf(HighLevelCommand.ApproveTrain(train))
		return when (outcome) {
			is AppliedOutcome.Approved -> outcome.admitted && outcome.trainId == train
			is AppliedOutcome.CommandOutcome -> outcome.applied && outcome.call == call
			is AppliedOutcome.ParentOutcome -> outcome.applied && outcome.call == call
			else -> false
		}
	}

	/**
	 * Appends the active-train lines, the queued count and the queued-train lines, cut to the
	 * [PromptPart.TRAINS] budget (Issue #1637): active trains first, in snapshot order, then the [approvedNow] ones,
	 * then the [queued] ones; a cut
	 * keeps the longest prefix that fits and ends the list with the left-out line. The queued count line is part
	 * of [PromptPart.CYCLE_FRAME] and stays. A cut is recorded on [cuts] with the active trains it left out.
	 *
	 * @return whether the lists were cut.
	 */
	@Suppress("LongParameterList")
	private fun StringBuilder.appendTrainLists(
		observation: DispatchObservation,
		nextHopOutcomes: Map<String, NextHopOutcome>,
		approvedNow: List<String>,
		queued: List<String>,
		stationFull: Boolean,
		cuts: CyclePromptCuts?
	): Boolean {
		val runningIds = observation.snapshot.trainPositions.map { it.trainId }
		val activeIds = runningIds + approvedNow
		val activeLines =
			runningIds.map { renderActiveTrainLine(it, observation, nextHopOutcomes.getValue(it)) } +
				approvedNow.map { "- $it (active) -> just approved, it enters now; it needs no call this cycle." }
		val queuedLines = queued.map { renderQueuedTrainLine(it, stationFull) }
		val fitted = promptBudget.fitLines(PromptPart.TRAINS, activeLines + queuedLines) { "… $it more trains not shown" }
		val shown = if (fitted.cut) fitted.lines.dropLast(1) else fitted.lines
		shown.take(activeLines.size).forEach { appendLine(it) }
		appendLine("Queued (unapproved) trains: ${queued.size}")
		shown.drop(activeLines.size).forEach { appendLine(it) }
		if (fitted.cut) {
			appendLine(fitted.lines.last())
			cuts?.record(PromptPart.TRAINS, activeIds.drop(shown.size))
		}
		return fitted.cut
	}

	/**
	 * Renders one active train's row in the current-state train list, appending the NEXT SECTION
	 * fact so the model can name the one route request that helps this train this cycle.
	 *
	 * [nextHopOutcome] must come from a single [NextHopResolver.resolveAll] call covering every
	 * active train rendered in this cycle's message — see [render]'s "NEXT SECTION facts"
	 * KDoc — never from a fresh per-train [NextHopResolver.resolve] call, or the same-tick
	 * same-target dedup that call site exists to provide is silently lost.
	 *
	 * ## Field style, quoted names, never a block id
	 *
	 * [NextHopOutcome.Hop.fromSignalName]/[NextHopOutcome.Hop.toTargetName] come from
	 * [cz.vutbr.fit.interlockSim.sim.BlockInputObservation.towardSemaphoreName] and the
	 * target `NextHopResolver` takes from `chosenTargetName()` (the `ReservationTargetPolicy` pick over
	 * [cz.vutbr.fit.interlockSim.sim.BlockInputObservation.candidateTargets], Issue #970) —
	 * signal or InOut names, both legal `request_route` endpoints — never
	 * [cz.vutbr.fit.interlockSim.sim.BlockInputObservation.blockId]. See this class's
	 * [render] KDoc ("Never render a name the model cannot use as an argument") for why
	 * that distinction matters.
	 *
	 * ## "No next target" is never "blocked" or "occupied"
	 *
	 * Per [cz.vutbr.fit.interlockSim.sim.BlockInputObservation.candidateTargets]'s own contract, a
	 * candidate list with no available entry means "no forward-reservation target applies", not
	 * "the track ahead is occupied" — [NextHopOutcome.NoSectionReservable]'s rendered wording must
	 * never claim otherwise, and must never invite a route request the kernel has no target for.
	 * The same rule applies to [NextHopOutcome.ClaimedByAnotherTrain]: the section is not occupied
	 * or blocked, it is simply going to a different train this cycle.
	 *
	 * ## Standing at a signal reads the same perception field the tool guard reads
	 *
	 * [cz.vutbr.fit.interlockSim.dispatcher.agents.tools.RequestRouteTool]'s own origin guard and
	 * this clause read one shared predicate, [standingAtSignalName] — `velocity == 0.0` and a
	 * non-blank [cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading.signalAheadName] — so the
	 * prompt's "standing at signal" clause and the tool's rejection can never disagree about
	 * whether a train is stopped in front of a named signal.
	 */
	private fun renderActiveTrainLine(
		trainId: String,
		observation: DispatchObservation,
		nextHopOutcome: NextHopOutcome
	): String {
		val perception = observation.snapshot.trainPerception(trainId)
		val clauses = mutableListOf<String>()
		perception?.destinationInOutName?.takeIf { it.isNotBlank() }?.let {
			clauses += "exit via \"$it\""
		}
		perception?.standingAtSignalName()?.let { clauses += "standing at signal \"$it\" (STOP)" }
		clauses += renderNextHopClause(trainId, nextHopOutcome)
		return "- $trainId (active) -> ${clauses.joinToString("; ")}"
	}

	/**
	 * Renders the tail clause of an active train's line for [outcome], exhaustively over the
	 * sealed [NextHopOutcome] type — the compiler enforces coverage here the same way
	 * [renderAppliedOutcome] does over [AppliedOutcome].
	 */
	private fun renderNextHopClause(
		trainId: String,
		outcome: NextHopOutcome
	): String =
		if (toolSurface == ToolSurface.V2) {
			V2SystemPrompt.nextHopClause(outcome, via = v2ViaOf(trainId, outcome))
		} else {
			renderV1NextHopClause(outcome)
		}

	/** The `via` of [trainId]'s V2 NEXT SECTION, read on the snapshot the V2 tools pre-check against (D2, #1639). */
	private fun v2ViaOf(
		trainId: String,
		outcome: NextHopOutcome
	): String? {
		val inputs = v2Inputs ?: return null
		val hop = outcome as? NextHopOutcome.Hop ?: return null
		return V2NextHopVia.of(trainId, hop, inputs.snapshot(), inputs.routeTable)
	}

	private fun renderV1NextHopClause(outcome: NextHopOutcome): String =
		when (outcome) {
			is NextHopOutcome.Hop -> {
				"NEXT SECTION to reserve: from \"${outcome.fromSignalName}\" to \"${outcome.toTargetName}\" " +
					"— the one route request that helps this train now."
			}

			NextHopOutcome.RouteAlreadySet -> {
				"route already set — needs nothing this cycle."
			}

			NextHopOutcome.NoSectionReservable -> {
				"no section ahead is reservable this cycle — make no route request for this train; it waits."
			}

			is NextHopOutcome.ClaimedByAnotherTrain -> {
				"section to \"${outcome.toTargetName}\" is going to another train this cycle — make no route " +
					"request for this train; it is re-evaluated next cycle."
			}
		}

	/**
	 * Renders one queued train's row: approve-only, deliberately naming no topology endpoint at
	 * all. A queued train cannot legally start a route from anywhere yet —
	 * [cz.vutbr.fit.interlockSim.dispatcher.agents.tools.RequestRouteTool]'s queued-origin guard
	 * rejects every non-InOut origin for it, and the entry InOut itself is not exposed on
	 * [cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation] — so printing its destination here
	 * only invited a `request_route` call the tool would refuse. The sole legal action this cycle
	 * is `approve_train` — except at the active-train limit, where the row offers no call, because
	 * no approval can succeed there (Issue #1805).
	 */
	private fun renderQueuedTrainLine(
		trainId: String,
		stationFull: Boolean
	): String =
		if (stationFull) {
			"- $trainId (queued) -> station full; it waits and needs no call this cycle."
		} else {
			"- $trainId (queued) -> needs approve_train only — its first route is offered on a later " +
				"cycle, once it is running."
		}

	/**
	 * Renders the "OUTCOMES OF YOUR PREVIOUS ACTIONS" block from [outcomes], or the empty string
	 * when [outcomes] is empty.
	 *
	 * ## Design rules this must keep (binding)
	 *
	 * - trainId + endpoints + outcome + reason are rendered for every request_route outcome; the
	 *   [AppliedOutcome.OriginNotContiguous.reason] is carried through **verbatim** — it already
	 *   names the offending origin and the legal alternatives, and paraphrasing it would drop
	 *   exactly the information this block exists to surface.
	 * - [AppliedOutcome.GeometricallyImpossible] is rendered apart from
	 *   [AppliedOutcome.OriginNotContiguous] (a permanent refusal, #1007) with its reason verbatim,
	 *   and neither rendering carries a retry hint (D9).
	 * - [AppliedOutcome.Conflicted.blockName] is deliberately **not** rendered — no block id
	 *   belongs next to train-facing context; only the conflicting train ([AppliedOutcome.Conflicted.existingOwner])
	 *   is named.
	 * - Every line is a plain `"- "` bullet, never a numbered line (`^\s*\d+[.)]\s`) — B3's
	 *   no-menu test covers this surface.
	 * - No "option"/"select"/"choose one" substrings anywhere in this block.
	 * - Empty input renders nothing at all, not an empty header — symmetric with
	 *   [CycleHistory.renderPromptBlock] for the same reason: the two arms of a comparison must
	 *   differ by the presence of the block, never by a stray header line.
	 */
	private fun renderAppliedOutcomesBlock(
		outcomes: List<AppliedOutcome>,
		cuts: CyclePromptCuts?
	): String {
		if (outcomes.isEmpty()) return ""
		// Issue #1637: cut to the OUTCOME_LINES budget from the end, ending with the left-out line.
		val fitted =
			promptBudget.fitLines(PromptPart.OUTCOME_LINES, outcomes.map { "- ${renderAppliedOutcome(it)}" }) {
				"… $it more outcome lines not shown"
			}
		if (fitted.cut) cuts?.record(PromptPart.OUTCOME_LINES)
		return buildString {
			appendLine("OUTCOMES OF YOUR PREVIOUS ACTIONS (since your last cycle):")
			fitted.lines.forEach { appendLine(it) }
		}
	}

	/**
	 * Renders one [AppliedOutcome] as a single line (no trailing newline), exhaustively over the
	 * sealed [AppliedOutcome] type — the compiler enforces coverage here the same way
	 * [cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier.applyDecision] does over
	 * [HighLevelCommand], so a future outcome subtype fails to compile instead of silently
	 * rendering nothing.
	 */
	private fun renderAppliedOutcome(outcome: AppliedOutcome): String =
		when (outcome) {
			is AppliedOutcome.Reserved -> {
				requestRouteHeader(outcome.trainId, outcome.fromEndpointName, outcome.toEndpointName) +
					"applied — ${outcome.blocksCount} block(s) reserved."
			}

			is AppliedOutcome.Blocked -> {
				requestRouteHeader(outcome.trainId, outcome.fromEndpointName, outcome.toEndpointName) +
					"REFUSED — all paths blocked (${outcome.attemptedPaths} path(s) attempted)."
			}

			is AppliedOutcome.Conflicted -> {
				// Deliberately omits outcome.blockName — see this method's caller KDoc.
				requestRouteHeader(outcome.trainId, outcome.fromEndpointName, outcome.toEndpointName) +
					"REFUSED — conflict: block held by ${outcome.existingOwner}."
			}

			is AppliedOutcome.NoRoute -> {
				requestRouteHeader(outcome.trainId, outcome.fromEndpointName, outcome.toEndpointName) +
					"REFUSED — no route exists between these endpoints."
			}

			// Issue #973: refused before pathfinding -- the topology was never searched, so name the
			// endpoint the model has to correct instead of claiming no route exists.
			is AppliedOutcome.UnresolvedEndpoint -> {
				requestRouteHeader(outcome.trainId, outcome.fromEndpointName, outcome.toEndpointName) +
					"REFUSED — endpoint '${outcome.endpointName}' does not exist on this network."
			}

			// The kernel's reason already names the offending origin and every legal alternative
			// for this train, so it is carried through verbatim rather than paraphrased.
			is AppliedOutcome.OriginNotContiguous -> {
				requestRouteHeader(outcome.trainId, outcome.fromEndpointName, outcome.toEndpointName) +
					"REFUSED — ${outcome.reason}"
			}

			// Issue #903: a permanent impossibility, not ordinary contention (classes: see
			// ReservationResult.GeometricallyImpossible). The kernel's reason is carried through verbatim.
			is AppliedOutcome.GeometricallyImpossible -> {
				requestRouteHeader(outcome.trainId, outcome.fromEndpointName, outcome.toEndpointName) +
					"REFUSED — geometrically impossible, this origin can never reach that target: ${outcome.reason}"
			}

			// Issue #1066: no block was busy -- the model must not retry the identical request. Tell
			// it what to do instead of "all paths blocked".
			is AppliedOutcome.DivergesFromHeldRoute -> {
				requestRouteHeader(outcome.trainId, outcome.fromEndpointName, outcome.toEndpointName) +
					"REFUSED — the train's route already continues toward ${outcome.heldTarget} on " +
					"another track; extend from ${outcome.heldTarget} or cancel the route first."
			}

			// Issue #1465: the plan is stale; the kernel's reason names what changed between N and D.
			is AppliedOutcome.PreconditionChanged -> {
				requestRouteHeader(outcome.trainId, outcome.fromEndpointName, outcome.toEndpointName) +
					"REFUSED — the state changed since this route was planned: ${outcome.reason}"
			}

			is AppliedOutcome.Released -> {
				if (outcome.deferredBlockIds.isNotEmpty()) {
					"cancel_route for \"${outcome.trainId}\": not fully applied — every other block was freed; " +
						"these stay reserved (${outcome.deferredBlockIds.joinToString(", ")}): the train stands " +
						"on or may still enter some of them, or the release cannot yet cut the route past them. " +
						"Repeating cancel_route frees nothing more until the train has moved on or the kept " +
						"blocks' booking windows (1 s) have closed; to move the train on, extend its route instead."
				} else if (outcome.anyReleased) {
					"cancel_route for \"${outcome.trainId}\": applied."
				} else {
					"cancel_route for \"${outcome.trainId}\": applied — no reservation was held."
				}
			}

			// Issue #1923: the V1 line is frozen (owner ruling). A useless approval below the cap still reads "applied.".
			is AppliedOutcome.Approved -> {
				if (!outcome.liveCapReached) {
					"approve_train for \"${outcome.trainId}\": applied."
				} else {
					"approve_train for \"${outcome.trainId}\": REFUSED — station is at capacity."
				}
			}

			is AppliedOutcome.DroppedInvalid -> {
				"${outcome.commandType} for \"${outcome.trainId}\": REFUSED — ${outcome.message}"
			}

			// Issue #1481: refused at the drain as too old (ADR part 1 §3.2: code and class, never N, D or K).
			is AppliedOutcome.Stale -> {
				"${outcome.commandType} for \"${outcome.trainId}\": REFUSED (${outcome.denial.code.name}, " +
					"${outcome.denial.denialClass.name}) — planned on an older state of the station than the one " +
					"it reached; plan it again on this observation."
			}

			// Issue #1572: one line per parent of several low-level commands; no V1 command produces it.
			is AppliedOutcome.ParentOutcome -> {
				renderParentOutcome(outcome)
			}

			// Issue #1588: the one line of a V2 tool call, headed by the call as the model made it.
			is AppliedOutcome.CommandOutcome -> {
				"${outcome.call}: ${CommandOutcomeText.of(outcome)}"
			}

			// Issue #1630: a V2 call the operator rejected in its SEMI_AUTO row; not a denial.
			is AppliedOutcome.OperatorRejected -> {
				CommandOutcomeText.lineOf(outcome)
			}
		}

	/** The line of a parent of several low-level commands (Issue #1572): applied, or its first refusal. */
	private fun renderParentOutcome(outcome: AppliedOutcome.ParentOutcome): String {
		outcome.call?.let { return "$it: ${CommandOutcomeText.ofParent(outcome)}" }
		val head = "${outcome.commandType} for \"${outcome.trainId}\": "
		val denial = outcome.denial
		if (outcome.applied || denial == null) return head + "applied."
		val changed =
			if (outcome.stillChanged.isEmpty()) {
				"nothing changed."
			} else {
				"still changed: ${outcome.stillChanged.joinToString("; ")}."
			}
		// ADR part 1 §3.2: a stale refusal names its code and class, never N, D or K.
		val why =
			if (denial is Denial.Stale) {
				"planned on an older state of the station than the one it reached"
			} else {
				denial.detail
			}
		return head + "REFUSED (${denial.code.name}, ${denial.denialClass.name}) — $why; " + changed
	}

	/**
	 * Common `request_route`-outcome line prefix shared by every [AppliedOutcome] subtype that
	 * carries [from]/[to] endpoint names, factored out of [renderAppliedOutcome] to keep each
	 * branch within the 120-column line-length limit.
	 */
	private fun requestRouteHeader(
		trainId: String,
		from: String,
		to: String
	): String = "request_route for \"$trainId\" ($from -> $to): "
}
