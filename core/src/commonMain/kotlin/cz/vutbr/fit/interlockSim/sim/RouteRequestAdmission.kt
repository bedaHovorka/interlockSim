/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/**
 * The guards a dispatcher's route request must pass before it reaches the kernel: the one source
 * the request-route paths share (Issue #1414, spec SP3.1 #1456 Q6). A sibling of
 * [ReservationTargetPolicy], so the policy stays a pure function over candidate lists.
 *
 * It holds the origin rule, [legalOriginsOf], and the target guard, [admits] (Issue #1461), both
 * called by `:dispatcher-agent`'s `RequestRouteTool` and `ActionValidator` (the guard through
 * `NextSectionTargets`). The guard's eligibility and pick are [ReservationTargetPolicy]'s
 * ([ReservationTargetPolicy.eligibleTarget]); nothing here selects a target.
 *
 * ## Not a copy of `SwitchLegalPairs`
 *
 * [SwitchLegalPairs] answers a different question — "does this InOut pair have any switch-legal
 * route at all" — for the generator, through `RouteFinder.isRouteAvailable`, before a train exists.
 * The rules here answer "where may *this* train's next route start (and end) now", from the
 * train's perceived position. Neither can be derived from the other, so they stay separate.
 *
 * ## The front-block origin guard (1B-SP12.9)
 *
 * Demand 1B-SP12.9 asked for a stricter kernel guard beside
 * `RouteCandidateScreen.rejectNonContiguousStart`: the origin must bound the train's *front*
 * block. [legalOriginsOf] covers this for **one case only: a train standing at its stop signal**.
 * Such a train reports the block it has traversed up to that signal as its front section
 * (Issue #788), so [LegalOrigins.AtSignal] is the front block's far boundary there (pinned by
 * `StandingOriginBoundsFrontBlockTest`). A train without a front section is held to its entry.
 * Other cases are not covered:
 * - a block can also be bounded by a switch;
 * - a train can stop short of its signal (a mid-block standstill, the ownership-conflict window),
 *   where the signal ahead does not bound its front block;
 * - for a moving train the front boundary is ambiguous mid-transition, and a forward extension
 *   legitimately starts at the held route's end, beyond the front block.
 * - known behaviour (#1461 R2): a train standing at its signal ahead whose held route already runs
 *   past that signal is held to the signal, so an extension from the held route end is refused
 *   while the NEXT SECTION line may offer it. It is transient in V1 (the cleared signal starts the
 *   train at the next step) and V2 `set_route` removes it; a change needs a traffic-simulation-expert
 *   ruling.
 * In all of these the kernel's contiguity guard ("any footprint block") stays the rule on purpose.
 * A kernel front-block guard would refuse legitimate extensions there and adds nothing at a stop
 * signal, so none is added.
 *
 * @since Issue #1414
 */
object RouteRequestAdmission {
	/**
	 * The facts [legalOriginsOf] reads about one train. The snapshot overload builds them from a
	 * [SimulationSnapshot]; a caller that holds the same facts in another projection (the
	 * dispatcher observation's `TrainView`) builds them directly, so both apply one rule.
	 *
	 * @property queuedEntryInOutName The InOut the train waits at in the admission queue
	 *   ([QueuedTrainObservation.entryInOutName]; queued trains are not in the snapshot), `null` when it
	 *   is not queued (Issue #1415).
	 * @property isActive The train is approved and has a perception.
	 * @property frontSectionName The block holding the train's front, `null` before it has entered.
	 * @property timetableOriginName The InOut the train's timetable enters at, if known.
	 * @property signalAheadName The next semaphore ahead, `null` when no path is set.
	 * @property velocity The train's speed in m/s.
	 */
	data class OriginFacts(
		val queuedEntryInOutName: String?,
		val isActive: Boolean,
		val frontSectionName: String?,
		val timetableOriginName: String?,
		val signalAheadName: String?,
		val velocity: Double
	)

	/** Where a train's next route may start; [accepts] is the membership test both callers apply. */
	sealed interface LegalOrigins {
		/** Every origin this rule accepts. */
		val names: Set<String>

		/** Whether a route starting at [fromEndpointName] satisfies this rule. */
		fun accepts(fromEndpointName: String): Boolean = fromEndpointName in names

		/**
		 * A queued train has not entered: its route starts at its entry InOut (Issue #1415), the one
		 * member of [names]; empty when the entry is blank, which refuses every origin.
		 */
		data class AtInOut(
			override val names: Set<String>
		) : LegalOrigins

		/**
		 * An approved train that has not entered and is not standing at a signal: its timetable
		 * entry [entryInOut], or the [signalAhead] its entry route already reaches.
		 */
		data class AtEntry(
			val entryInOut: String,
			val signalAhead: String?
		) : LegalOrigins {
			override val names: Set<String> get() = setOfNotNull(entryInOut, signalAhead)
		}

		/**
		 * A train standing at [signal]: its route starts there. [entryInOut] is set when the train
		 * has not entered yet (its entry route reaches [signal]); the request-route tool words its
		 * refusal from it.
		 */
		data class AtSignal(
			val signal: String,
			val entryInOut: String? = null
		) : LegalOrigins {
			override val names: Set<String> get() = setOf(signal)
		}
	}

	/**
	 * The legal origins of [trainId]'s next route, read from [snapshot]; `null` when no origin rule
	 * applies (a moving train on the network, or a train neither queued nor active).
	 *
	 * [queued] is the train's queue entry, `null` when it is not queued; it comes from the caller,
	 * because the snapshot lists approved trains only. [inOutNames] are the network's InOuts; without
	 * them the queued rule is inert.
	 */
	fun legalOriginsOf(
		snapshot: SimulationSnapshot,
		trainId: String,
		queued: QueuedTrainObservation?,
		inOutNames: Set<String>
	): LegalOrigins? {
		val perception = snapshot.trainPerception(trainId)
		val facts =
			OriginFacts(
				queuedEntryInOutName = queued?.entryInOutName,
				isActive = perception != null,
				frontSectionName = perception?.frontSectionName,
				timetableOriginName = snapshot.trainTimetable(trainId)?.originInOutName,
				signalAheadName = perception?.signalAheadName,
				velocity = perception?.velocity ?: 0.0
			)
		return legalOriginsOf(facts, inOutNames)
	}

	/**
	 * The rule itself, over [facts]:
	 *
	 * - a queued, not yet active train: its entry InOut ([LegalOrigins.AtInOut], Issue #1415); a blank
	 *   entry gives an empty set, which refuses every origin (fail closed, never "every InOut");
	 * - an active train without a front section and with a timetable origin: that origin plus the
	 *   signal ahead ([LegalOrigins.AtEntry]), narrowed to the signal when the train stands at it
	 *   ([LegalOrigins.AtSignal] with `entryInOut`);
	 * - any other active train standing at a signal ([standingAtSignalName]): that signal;
	 * - otherwise `null`: a moving train's origin is the kernel's contiguity guard's business.
	 */
	fun legalOriginsOf(
		facts: OriginFacts,
		inOutNames: Set<String>
	): LegalOrigins? {
		if (!facts.isActive) {
			val entry = facts.queuedEntryInOutName ?: return null
			if (inOutNames.isEmpty()) return null
			return LegalOrigins.AtInOut(setOfNotNull(entry.takeIf { it.isNotBlank() }))
		}
		val standing = standingSignalName(facts.velocity, facts.signalAheadName)
		if (facts.frontSectionName == null) {
			val entry = facts.timetableOriginName?.takeIf { it.isNotBlank() }
			if (entry != null) {
				return if (standing != null) {
					LegalOrigins.AtSignal(standing, entryInOut = entry)
				} else {
					LegalOrigins.AtEntry(entry, facts.signalAheadName?.takeIf { it.isNotBlank() })
				}
			}
		}
		return standing?.let { LegalOrigins.AtSignal(it) }
	}

	/**
	 * A refused route target ([admits]): the typed pre-check denial plus the two facts a caller words
	 * its model-facing text from.
	 *
	 * @property denial The denial; its [Denial.alternatives] are the targets to request instead
	 *   (the [pick] when there is one, else the sorted [ahead] list for `TARGET_NOT_NEXT_SECTION`, the
	 *   own exit for `HOLDING_FOR_OWN_EXIT`). Its detail is this rule's own English text; a caller
	 *   that shows the refusal to a model replaces it with its own wording.
	 * @property pick The train's NEXT SECTION target ([ReservationTargetPolicy.eligibleTarget]) the
	 *   refusal names, or `null` when none applies.
	 * @property ahead Every candidate listed one section ahead of the origin for this train, sorted.
	 * @property heldForReachingTrack `true` for the Issue #1655 form of `HOLDING_FOR_OWN_EXIT`: the train waits for a
	 *   station track from which its own exit is reachable (the busy ones are the alternatives), not for the exit
	 *   itself; a caller words the two forms apart.
	 */
	data class TargetRefusal(
		val denial: Denial.Plain,
		val pick: String?,
		val ahead: List<String>,
		val heldForReachingTrack: Boolean = false
	)

	/**
	 * The target guard of a section-hop route request (Issue #1461, spec SP3.1 #1456 Q6): may
	 * [trainId]'s route from [from] end at [to]? Returns `null` when it may (or when the rule is
	 * inert), else the [TargetRefusal]. One rule for every surface: the V1 `request_route` tool and
	 * `ActionValidator` reach it through `NextSectionTargets` for Signal targets only (an InOut target
	 * returns earlier there, and the frozen `TARGET_NOT_TRAIN_DESTINATION` rule already refuses every exit
	 * but the train's own); the first live producer of `HOLDING_FOR_OWN_EXIT` is V2 `set_route`, which
	 * calls this directly.
	 *
	 * The inputs considered are those owned by [trainId], facing [from], with a non-empty candidate
	 * list, [inner] before [outer] (the fixed order the shell produces them in). Verdicts, first match
	 * wins:
	 * 1. **Inert** (`null`) when there is no such input: no comparison is possible (a look-ahead
	 *    request, a path extended beyond the signal without awaiting an extension, a queued train, an
	 *    empty snapshot), never "every target is wrong".
	 * 1a. `TRAIN_DWELLING` when such an input says the train still awaits its planned departure
	 *    ([BlockInputObservation.ownerAwaitsPlannedDeparture], Issue #1590): nothing is granted before the
	 *    ready second — also callable on its own, before the callers' scope and target filters
	 *    ([RouteRequestAdmission.dwellingRefusal]).
	 * 2. `TARGET_NOT_NEXT_SECTION` when [to] is not among those inputs' candidates (Issue #1378): it is
	 *    behind the train, sideways, or more than one section away.
	 * 3. `HOLDING_FOR_OWN_EXIT` when [to] is a station exit other than the train's own while the
	 *    input holds out for its blocked own exit ([ReservationTargetPolicy.isHoldingOutForOwnExit],
	 *    the [ReservationTargetPolicy.OWN_EXIT_WAIT_BOUND_SECONDS] wait of Issue #1299).
	 * 3b. `HOLDING_FOR_OWN_EXIT` ([TargetRefusal.heldForReachingTrack]) when [to] cannot reach the own exit while the
	 *    input holds out for a track that can
	 *    ([ReservationTargetPolicy.isHoldingOutForReachingTrack], Issue #1655: a planned train whose tracks toward
	 *    its exit are all busy); the alternatives are those busy tracks. A busy track toward the exit is admitted.
	 *    In the live callers [to] is a signal there; a direct reader (the V2 `set_route` tools) may also name an
	 *    InOut, which this verdict refuses the same way when the own exit is not itself a candidate.
	 * 4. `TARGET_NOT_TOWARD_OWN_EXIT` when the input's eligible pick `e`
	 *    ([ReservationTargetPolicy.eligibleTarget]) leads toward the train's own exit and [to] does not;
	 *    the alternative is `[e]`. "Toward" means the own exit itself as a station-exit candidate, or a
	 *    signal in [BlockInputObservation.destinationReachableVia] (Issue #1387). Whenever a toward
	 *    candidate is available the pick is one, so this refuses exactly "away from the exit while a
	 *    way toward it is free", and it never refuses when no toward candidate is available.
	 * 5. Admitted otherwise, including a listed but unavailable [to] (the kernel answers it) and
	 *    every request while "toward" cannot be decided.
	 *
	 * Verdicts 3, 3b and 4 read the input that lists [to] (the first in that order; on real data a train
	 * has at most one such input per tick). The pick itself is always admitted (pinned by
	 * `NextSectionTargetsAcceptRuleBasedPicksTest`), so the guard never blocks the move the control
	 * arm would make.
	 *
	 * Reading [BlockInputObservation.candidateTargets] here is a membership and toward-exit check
	 * only; this function never selects a target (`TargetSelectionSingleEntryTest` allow-list).
	 */
	fun admits(
		inner: List<BlockInputObservation>,
		outer: List<BlockInputObservation>,
		trainId: String,
		from: String,
		to: String
	): TargetRefusal? {
		val matching = (inner + outer).filter { it.isInputOf(trainId, from) }
		if (matching.isEmpty()) return null
		// Verdict 1a scans the already-filtered matches; the standalone dwell entry scans the raw lists once.
		matching.firstOrNull { it.ownerAwaitsPlannedDeparture }?.let { dwelling ->
			return dwellingRefusal(dwelling, trainId, from, to)
		}
		val ahead =
			matching
				.flatMap { it.candidateTargets }
				.map { it.name }
				.toSet()
				.sorted()
		val listing = matching.firstOrNull { input -> input.candidateTargets.any { it.name == to } }
		if (listing == null) {
			val pick = matching.firstNotNullOfOrNull { ReservationTargetPolicy.eligibleTarget(it) }
			return refusal(
				DenialCode.TARGET_NOT_NEXT_SECTION,
				"'$to' is not listed one section ahead of '$from' for $trainId",
				pick,
				ahead,
				alternatives = pick?.let(::listOf) ?: ahead
			)
		}
		val destination = listing.destinationName
		val toIsExit = listing.candidateTargets.any { it.name == to && it.kind == SeparatorKind.IN_OUT }
		if (toIsExit && to != destination && ReservationTargetPolicy.isHoldingOutForOwnExit(listing)) {
			return refusal(
				DenialCode.HOLDING_FOR_OWN_EXIT,
				"$trainId waits for its own exit '$destination' (up to " +
					"${ReservationTargetPolicy.OWN_EXIT_WAIT_BOUND_SECONDS.toInt()} s); '$to' is another exit",
				pick = null,
				ahead = ahead,
				alternatives = listOfNotNull(destination)
			)
		}
		if (to !in listing.destinationReachableVia && ReservationTargetPolicy.isHoldingOutForReachingTrack(listing)) {
			return reachingTrackRefusal(listing, trainId, to, ahead)
		}
		val pick = ReservationTargetPolicy.eligibleTarget(listing)
		if (pick != null && listing.leadsTowardOwnExit(pick) && !listing.leadsTowardOwnExit(to)) {
			return refusal(
				DenialCode.TARGET_NOT_TOWARD_OWN_EXIT,
				"'$to' does not lead toward $trainId's exit '$destination'; '$pick' does",
				pick,
				ahead,
				alternatives = listOf(pick)
			)
		}
		return null
	}

	/**
	 * The dwell-only refusal of verdict 1a, callable on its own (Issue #1590, Copilot review round): the first
	 * input of [trainId] facing [from] that says the train still awaits its planned departure
	 * ([BlockInputObservation.ownerAwaitsPlannedDeparture], with a non-empty candidate list, [inner] before
	 * [outer]) refuses any [to] — an InOut exit included, which verdict 1a of [admits] would otherwise never
	 * see: the dispatcher callers apply their scope and target filters first and skip exactly those requests.
	 * `null` when no such input exists, so the callers fall through to their own rules.
	 */
	fun dwellingRefusal(
		inner: List<BlockInputObservation>,
		outer: List<BlockInputObservation>,
		trainId: String,
		from: String,
		to: String
	): TargetRefusal? =
		(inner.asSequence() + outer.asSequence())
			.firstOrNull { it.isInputOf(trainId, from) && it.ownerAwaitsPlannedDeparture }
			?.let { dwellingRefusal(it, trainId, from, to) }

	/**
	 * Whether this input is one the rule reads for [trainId] at [from]: owned by the train, facing that signal, with
	 * a candidate list (an empty list means no comparison is possible). The one definition of "the input of this
	 * train facing `from`", shared by [admits] and [dwellingRefusal] so the two cannot drift.
	 */
	private fun BlockInputObservation.isInputOf(
		trainId: String,
		from: String
	): Boolean = ownerTrainId == trainId && towardSemaphoreName == from && candidateTargets.isNotEmpty()

	/**
	 * The Issue #1655 form of `HOLDING_FOR_OWN_EXIT` (traffic-simulation-expert ruling on #1591, section 2; a WAIT
	 * code reused): [trainId] waits for a station track from which its own exit is reachable, so [to], which cannot
	 * reach it, is refused. The alternatives are the busy tracks that can (the usable ones: a too-short track,
	 * [BlockInputObservation.tooShortVia], is not an alternative the train could have taken, issue #1640).
	 */
	private fun reachingTrackRefusal(
		listing: BlockInputObservation,
		trainId: String,
		to: String,
		ahead: List<String>
	): TargetRefusal {
		val reaching =
			listing.candidateTargets
				.map { it.name }
				.filter { it in listing.destinationReachableVia && it !in listing.tooShortVia }
				.sorted()
		return refusal(
			DenialCode.HOLDING_FOR_OWN_EXIT,
			"$trainId waits for a station track from which its exit '${listing.destinationName}' is reachable " +
				"(${reaching.joinToString(", ") { "'$it'" }} held right now); '$to' cannot reach it",
			pick = null,
			ahead = ahead,
			alternatives = reaching
		).copy(heldForReachingTrack = true)
	}

	/**
	 * The `TRAIN_DWELLING` refusal (Issue #1590; ruling decision 6): [trainId] still awaits its planned departure
	 * at [from], so no route beyond it is granted before the ready second, which the reason names once known.
	 */
	private fun dwellingRefusal(
		input: BlockInputObservation,
		trainId: String,
		from: String,
		to: String
	): TargetRefusal {
		val ready = input.ownerReadySecond?.let { " until second ${it.toLong()}" } ?: ""
		return refusal(
			DenialCode.TRAIN_DWELLING,
			"$trainId awaits its planned departure at '$from'$ready; no route to '$to' is set before then",
			pick = null,
			ahead = input.candidateTargets.map { it.name }.sorted(),
			alternatives = emptyList()
		)
	}

	/**
	 * Whether an input of [inputs] owned by [trainId] and facing one of [from] lists [exitName] as a station-exit
	 * candidate one section ahead (Issue #1588): V2 `set_route` then lets [admits] judge another exit of the
	 * train's own line (Issue #1299) instead of refusing it `TARGET_NOT_TRAIN_DESTINATION`. A membership check
	 * only; it selects nothing.
	 */
	fun listsStationExit(
		inputs: List<BlockInputObservation>,
		trainId: String,
		from: Collection<String>,
		exitName: String
	): Boolean =
		inputs.any { input ->
			input.ownerTrainId == trainId &&
				input.towardSemaphoreName in from &&
				input.candidateTargets.any { it.name == exitName && it.kind == SeparatorKind.IN_OUT }
		}

	/**
	 * Whether [name] leads toward this input's own exit: the exit itself as a station-exit candidate,
	 * or a signal beyond which it is reachable.
	 */
	private fun BlockInputObservation.leadsTowardOwnExit(name: String): Boolean =
		name in destinationReachableVia ||
			(name == destinationName && candidateTargets.any { it.name == name && it.kind == SeparatorKind.IN_OUT })

	private fun refusal(
		code: DenialCode,
		detail: String,
		pick: String?,
		ahead: List<String>,
		alternatives: List<String>
	): TargetRefusal = TargetRefusal(Denial.Plain(code, detail, alternatives = alternatives), pick, ahead)
}

/**
 * The "standing at signal" predicate over one train's captured perception: the name of the signal
 * ahead when the train is stopped, `null` when it is moving or has no signal ahead. One definition
 * for every consumer that has to agree — [RouteRequestAdmission.legalOriginsOf], and in
 * `:dispatcher-agent` the "standing at signal" prompt clause and `NextSectionOfferCounter`'s
 * per-train standing count — so the prompt and the origin guard can never disagree about whether a
 * train is stopped in front of a named signal.
 *
 * A train with **no** perception is not standing either; deciding that is the caller's job, so
 * this sees one perception, not a train. Moved from `:dispatcher-agent` in Issue #1414.
 */
fun TrainPerceptionReading.standingAtSignalName(): String? = standingSignalName(velocity, signalAheadName)

private fun standingSignalName(
	velocity: Double,
	signalAheadName: String?
): String? = signalAheadName?.takeIf { velocity == 0.0 && it.isNotBlank() }
