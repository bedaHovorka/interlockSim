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

import cz.vutbr.fit.interlockSim.objects.core.TrackFacility

/**
 * The dispatcher's choice of forward-reservation target among the candidates the shell reports
 * (Issue #970): the route-selection act that [RuleBasedDispatcher] used to delegate to the shell.
 *
 * ## Policy
 * 1. **The train's own exit** (Issue #1278): when a destination is given — the timetable's `out`
 *    InOut, [BlockInputObservation.destinationName] — and it is an available station-exit
 *    candidate, it wins.
 * 2. **Wait for the own exit** (Issue #1299): when it is a candidate but not available (another
 *    train's route holds the throat), nothing is picked — the train waits and is reconsidered next
 *    tick — for as long as the shell's [BlockInputObservation.destinationWaitSeconds] stays below
 *    [OWN_EXIT_WAIT_BOUND_SECONDS] of simulation time.
 * 3. **A signal toward the own exit** (Issue #1387): when the own exit is not a station-exit
 *    candidate, the first available signal candidate from which it is reachable
 *    ([BlockInputObservation.destinationReachableVia]) wins — so a train is routed onto a platform
 *    track whose exit side offers its exit. No wait: when none is available, step 4 applies.
 * 3a. **The planned station track** (Issue #1590), checked before step 3: the first available signal of the
 *    train's planned station track ([BlockInputObservation.plannedVia]) wins. No wait.
 * 3b. **Wait for a track that reaches the own exit** (Issue #1655), only for a train with a planned station track
 *    ([BlockInputObservation.plannedVia] non-empty): when at least one signal candidate reaches the own exit
 *    ([BlockInputObservation.destinationReachableVia]) but none of them is available, nothing is picked — the train
 *    waits and is reconsidered next tick — instead of step 4 putting it on a track that cannot reach its exit. No
 *    wait bound here: the kernel's stall horizon stays the safety net. When no candidate reaches the exit, step 4
 *    applies as before.
 * 0. **The usable length** (Issue #1640, a hard filter): every signal candidate in
 *    [BlockInputObservation.tooShortVia] — a station track shorter than the train — is dropped from the candidates
 *    before any step below, so no step picks it, prefers it or waits for it. The reachable and planned sets stay as
 *    the shell reports them: every step reads them only against the filtered candidates, so the drop alone keeps a
 *    too-short track out, and a planned train whose planned track is itself too short keeps its step-3b gate
 *    (non-empty plannedVia) and waits for a usable track that reaches the exit instead of taking a non-reaching one
 *    (issue #1640 review round; the traffic-simulation-expert ruling's reason sentence applies the drop to the sets
 *    only where the candidates carry it). With an empty set (every shipped network) every pick is unchanged.
 * 4. **Otherwise the fixed order** (also once the wait reaches the bound, and whenever the shell
 *    reports no wait): station exits first, then signals; within one kind the
 *    interlocking's search order ([BlockInputObservation.candidateTargets] is already in that
 *    order); the first available one wins. The sort is stable and the interlocking already lists
 *    InOuts first, so on real data this is the first available candidate in list order —
 *    byte-identical to the pre-#970 `findNextReservationTarget` result.
 *
 * The destination decides between candidates **one section ahead**: it lets a train whose
 * own exit is reachable from here take it rather than the nearest one (Červený Újezd has two
 * exits per side; on `vyhybna.xml`, one exit per side, the pick is the same either way). Since
 * Issue #1387 it also steers one level: among signal candidates (the platform tracks seen from a
 * home signal) it prefers one from which the own exit is reachable, when one is available;
 * otherwise the signal a train is routed to is still the first available one. Its wait for the
 * own exit is bounded: a train
 * still held out after [OWN_EXIT_WAIT_BOUND_SECONDS] leaves by the next available exit. A full
 * destination-aware router remains Goal 19.
 *
 * A separate object rather than a [RuleBasedDispatcher] member because every dispatcher —
 * including `:dispatcher-agent`'s `NextHopResolver`, which tells an LLM which hop the
 * rule-based arm would make — must reach its target through this one policy (Issue #1152), and
 * since Issue #1461 through its one eligibility, [eligibleTarget].
 *
 * @since Issue #970
 */
object ReservationTargetPolicy {
	/**
	 * How long, in **simulation** seconds, a train holds out for its own exit while that exit is a
	 * candidate but not available (Issue #1299) before [pick] falls back to the fixed order. The
	 * wait is read from [BlockInputObservation.destinationWaitSeconds], which the shell measures; the
	 * bound keeps a holder that never releases (or a train that needs the waiting train's block to
	 * clear the throat) from holding the train up for ever — `ShuntingLoop` has no SP7 watchdog, so
	 * this bound is what breaks such a wait.
	 *
	 * **Value — confirmed by traffic-simulation-expert 2026-11-03:** 120 s, a clear margin above the
	 * measured time the holding train needs to clear the throat (1.6 × the longest natural wait). Measured 2026-11-03 with
	 * an unbounded wait, sampled on the 2 s control tick: in the seeded `CervenyUjezdRunTest` run
	 * Train #2 waits at `e32` for `east_exit_1` while Train #1 clears the throat — 14 s reported,
	 * free 16 s after the wait began. Over eleven `cerveny_ujezd.xml` runs (600 s, seeds 0-9 and
	 * 1163, uncapped generator) the longest wait that ended within the run lasted 76 s (median about
	 * 14 s); with 120 s none of them reaches the bound, so every train leaves by its own exit.
	 * On `vyhybna.xml` (one exit per side) the wait never changes a pick. The SP10 Červený Újezd
	 * control-arm re-baseline must log the longest natural wait; above 96 s (0.8 × this bound) the
	 * value is reopened.
	 *
	 * The shell rebuilds its wait record on every tick, so a wait restarts from `0.0` when the own
	 * exit drops out of the candidate list for even one tick; the bound counts the current
	 * uninterrupted wait only.
	 */
	const val OWN_EXIT_WAIT_BOUND_SECONDS: Double = 120.0

	/**
	 * `true` when [destinationName] is listed among [candidates] as a station exit
	 * ([SeparatorKind.IN_OUT]) that is **not** available — the state in which [pick] holds out for
	 * it (Issue #1299). The shell starts and keeps its wait clock exactly while this holds, so the
	 * shell and the policy share one definition of "waiting for the own exit".
	 */
	fun isWaitingForOwnExit(
		candidates: List<CandidateTarget>,
		destinationName: String?
	): Boolean =
		destinationName != null &&
			candidates.any { it.kind == SeparatorKind.IN_OUT && it.name == destinationName && !it.available }

	/**
	 * Chooses the target to reserve toward from [candidates], or `null` when none is available
	 * (the train waits and is reconsidered next tick).
	 *
	 * @param candidates The evaluated next separators in the interlocking's search order.
	 * @param destinationName The name of the station exit the train is timetabled to leave by, or
	 *   `null` for no preference (Issue #1278). Only an available [SeparatorKind.IN_OUT] candidate
	 *   of that name is preferred; a signal of the same name is not.
	 * @param destinationWaitSeconds How long, in simulation seconds, the train has waited for
	 *   [destinationName] while it is a candidate but not available (Issue #1299), or `null` when
	 *   no wait is reported — then a blocked own exit falls back at once, as before #1299.
	 * @param destinationReachableVia Names of signal candidates from which [destinationName] is
	 *   reachable (Issue #1387); an available one is preferred when the own exit is not itself a
	 *   station-exit candidate. Empty (the default) keeps the order of steps 1, 2 and 4.
	 * @param plannedVia The signal candidates of the train's planned station track (Issue #1590): the first
	 *   available one is taken before step 3, never waited for. Being non-empty is also the gate of step 3b
	 *   (Issue #1655): then a track that reaches the own exit is waited for instead of the fixed order.
	 *   Empty (the default) keeps every other order.
	 * @param tooShortVia The signal candidates that lead onto a station track shorter than the train (Issue #1640):
	 *   dropped before every step. Empty (the default) changes no pick. The reachable and planned sets are NOT
	 *   filtered against it: the gates read them raw, and the candidate list is what keeps a too-short track
	 *   unpicked, unpreferred and never waited for.
	 * @return The available exit named [destinationName] if there is one; `null` while the train
	 *   waits for that exit below [OWN_EXIT_WAIT_BOUND_SECONDS]; otherwise the first available
	 *   signal in [destinationReachableVia]; `null` while a planned train waits for a track that
	 *   reaches its own exit (Issue #1655); else the first available candidate, station exits
	 *   before signals; `null` when [candidates] is empty or none is available.
	 */
	fun pick(
		candidates: List<CandidateTarget>,
		destinationName: String? = null,
		destinationWaitSeconds: Double? = null,
		destinationReachableVia: Set<String> = emptySet(),
		plannedVia: Set<String> = emptySet(),
		tooShortVia: Set<String> = emptySet()
	): CandidateTarget? {
		val filtered = usable(candidates, tooShortVia)
		val ownExit =
			destinationName?.let { destination ->
				filtered.firstOrNull { it.kind == SeparatorKind.IN_OUT && it.name == destination && it.available }
			}
		return when {
			ownExit != null -> {
				ownExit
			}

			holdsOutForOwnExit(filtered, destinationName, destinationWaitSeconds) -> {
				null
			}

			else -> {
				towardPlannedTrack(filtered, plannedVia)
					?: towardOwnExit(filtered, destinationName, destinationReachableVia)
					?: fixedOrderUnlessHoldingOut(filtered, destinationName, destinationReachableVia, plannedVia)
			}
		}
	}

	/**
	 * Step 4, the fixed order, unless a planned train holds out for a track that reaches its own exit (step 3b,
	 * Issue #1655): then `null`.
	 */
	private fun fixedOrderUnlessHoldingOut(
		candidates: List<CandidateTarget>,
		destinationName: String?,
		destinationReachableVia: Set<String>,
		plannedVia: Set<String>
	): CandidateTarget? {
		if (holdsOutForReachingTrack(candidates, destinationName, destinationReachableVia, plannedVia)) return null
		return candidates.sortedBy { it.kind.rank }.firstOrNull { it.available }
	}

	/**
	 * Issue #1655 (traffic-simulation-expert ruling on #1591, section 2): whether [pick] denies now so a train with a
	 * non-empty [plannedVia] waits for a track from which its own exit is reachable — at least one signal candidate is
	 * in [destinationReachableVia] and none of them is available. Not when the own exit is itself a station-exit
	 * candidate (the #1278/#1299 rules decide), and never with an empty [plannedVia], so every other example keeps its
	 * pick.
	 *
	 * The gate is [plannedVia], not the planned track as such: the shell sets it to the planned track's signals that
	 * are also in [destinationReachableVia] (`ShuntingLoop.plannedViaFor`). A timetabled train whose planned track is
	 * not a reaching candidate at this input therefore has an empty [plannedVia] and keeps the fixed order (step 4).
	 */
	private fun holdsOutForReachingTrack(
		candidates: List<CandidateTarget>,
		destinationName: String?,
		destinationReachableVia: Set<String>,
		plannedVia: Set<String>
	): Boolean {
		if (plannedVia.isEmpty() || destinationName == null) return false
		if (candidates.any { it.kind == SeparatorKind.IN_OUT && it.name == destinationName }) return false
		val reaching = candidates.filter { it.kind == SeparatorKind.SEMAPHORE && it.name in destinationReachableVia }
		return reaching.isNotEmpty() && reaching.none { it.available }
	}

	/**
	 * Issue #1590 (traffic-simulation-expert ruling, decision 4): the first available signal candidate of the
	 * train's planned station track ([plannedVia]), in list order, or `null` when there is none. No wait: a busy
	 * planned track leaves the #1387 step and the fixed order to pick, so a use of another track is a deviation.
	 */
	private fun towardPlannedTrack(
		candidates: List<CandidateTarget>,
		plannedVia: Set<String>
	): CandidateTarget? {
		if (plannedVia.isEmpty()) return null
		return candidates.firstOrNull { it.kind == SeparatorKind.SEMAPHORE && it.available && it.name in plannedVia }
	}

	/**
	 * Issue #1387: the first available signal candidate from which [destinationName] is reachable
	 * ([destinationReachableVia]), in list order — or `null` when there is none, when there is no
	 * destination, or when the destination is itself a station-exit candidate (then the #1278 and
	 * #1299 rules decide alone). No wait: a busy reachable signal leaves the fixed order to pick.
	 */
	private fun towardOwnExit(
		candidates: List<CandidateTarget>,
		destinationName: String?,
		destinationReachableVia: Set<String>
	): CandidateTarget? {
		if (destinationName == null || destinationReachableVia.isEmpty()) return null
		if (candidates.any { it.kind == SeparatorKind.IN_OUT && it.name == destinationName }) return null
		return candidates.firstOrNull {
			it.kind == SeparatorKind.SEMAPHORE && it.available && it.name in destinationReachableVia
		}
	}

	/**
	 * Whether [pick] denies now so the train can wait for its blocked own exit (Issue #1299): the
	 * exit is a candidate but not available, the shell reports a wait, and that wait is still below
	 * [OWN_EXIT_WAIT_BOUND_SECONDS]. A `null` wait — an observation the shell did not measure —
	 * keeps the immediate #1278 fallback.
	 */
	private fun holdsOutForOwnExit(
		candidates: List<CandidateTarget>,
		destinationName: String?,
		destinationWaitSeconds: Double?
	): Boolean =
		destinationWaitSeconds != null &&
			destinationWaitSeconds < OWN_EXIT_WAIT_BOUND_SECONDS &&
			isWaitingForOwnExit(candidates, destinationName)

	/**
	 * The one next-section eligibility (Issue #1461, spec SP3.1 #1456 Q6): the target a forward
	 * reservation from [input] would be made to, or `null` when [input] is not eligible. Every
	 * dispatcher reaches it: `RuleBasedDispatcher.checkInput`, and in `:dispatcher-agent` the NEXT
	 * SECTION line (`NextHopResolver`) and the request-route guard ([RouteRequestAdmission.admits]).
	 *
	 * The state-keyed form of the Java `ShuntingLoop.checkOneEnd`:
	 * - `FREE`: never eligible;
	 * - `OCCUPIED`: eligible when the occupant approaches this input
	 *   ([BlockInputObservation.isApproachingThisInput]) and its path is not already extended beyond
	 *   it, unless it awaits an extension ([BlockInputObservation.awaitingRouteExtension], Issue #1060);
	 * - `RESERVED`: eligible when the path is set up toward this input
	 *   ([BlockInputObservation.pathSetUpTowardThisInput]) and not already extended beyond it.
	 *
	 * An eligible input then needs a pick ([chosenTargetName], bound once), and an awaiting train's
	 * pick must not be the end of the route it already holds ([BlockInputObservation.heldRouteEndName],
	 * Issue #1244): requesting it would re-grant the held route.
	 *
	 * Not eligible while [BlockInputObservation.ownerAwaitsPlannedDeparture] (Issue #1590): a train on its planned
	 * stop gets its departure route at the first control step at or after its ready second, not before.
	 *
	 * Callers keep their own same-tick dedup; it runs after this call, so the order of claims is the
	 * one `RuleBasedDispatcher` always had. Pinned row by row by `EligibleTargetTableTest`.
	 */
	fun eligibleTarget(input: BlockInputObservation): String? {
		// Issue #1590 (ruling, decision 6): nothing is set beyond the departure signal of a train that still
		// awaits its planned departure, so the control arm sets nothing and NEXT SECTION offers nothing.
		if (input.ownerAwaitsPlannedDeparture) return null
		val live =
			when (input.state) {
				TrackFacility.State.FREE -> {
					false
				}

				TrackFacility.State.OCCUPIED -> {
					input.isApproachingThisInput && (!input.pathAlreadyExtendedBeyond || input.awaitingRouteExtension)
				}

				TrackFacility.State.RESERVED -> {
					input.pathSetUpTowardThisInput && !input.pathAlreadyExtendedBeyond
				}
			}
		if (!live) return null
		val pick = input.chosenTargetName() ?: return null
		return pick.takeUnless { input.awaitingRouteExtension && it == input.heldRouteEndName }
	}

	/**
	 * Whether [pick] holds [input] out for its blocked own exit (Issue #1299): the condition
	 * [holdsOutForOwnExit] over the input's own facts, shared so [RouteRequestAdmission.admits]
	 * refuses another exit exactly while the pick waits (Issue #1461).
	 */
	fun isHoldingOutForOwnExit(input: BlockInputObservation): Boolean =
		holdsOutForOwnExit(input.candidateTargets, input.destinationName, input.destinationWaitSeconds)

	/**
	 * Whether [pick] holds [input] out for a station track that reaches its own exit (Issue #1655): the condition
	 * [holdsOutForReachingTrack] over the input's own facts, shared so [RouteRequestAdmission.admits] refuses a track
	 * that cannot reach the exit exactly while the pick waits (one policy, Issues #1152 and #1461).
	 */
	fun isHoldingOutForReachingTrack(input: BlockInputObservation): Boolean =
		holdsOutForReachingTrack(
			usable(input.candidateTargets, input.tooShortVia),
			input.destinationName,
			input.destinationReachableVia,
			input.plannedVia
		)

	/**
	 * Issue #1640: [candidates] without the signal candidates in [tooShortVia] (station tracks shorter than the
	 * train). An InOut is never dropped. The one place the length filter is applied.
	 */
	private fun usable(
		candidates: List<CandidateTarget>,
		tooShortVia: Set<String>
	): List<CandidateTarget> =
		if (tooShortVia.isEmpty()) {
			candidates
		} else {
			candidates.filterNot { it.kind == SeparatorKind.SEMAPHORE && it.name in tooShortVia }
		}

	/** Sort key for [pick]: exits first. Explicit so the order does not hang on enum declaration order. */
	private val SeparatorKind.rank: Int
		get() =
			when (this) {
				SeparatorKind.IN_OUT -> 0
				SeparatorKind.SEMAPHORE -> 1
			}
}

/**
 * The name this input's reservation would be made to, or `null` when no candidate is available —
 * [ReservationTargetPolicy.pick] applied to [BlockInputObservation.candidateTargets] with the
 * input's [BlockInputObservation.destinationName] (Issue #1278) and
 * [BlockInputObservation.destinationWaitSeconds] (Issue #1299), resolved from the same list
 * `RuleBasedDispatcher.checkInput` reads through [ReservationTargetPolicy.eligibleTarget], so the
 * two arms cannot disagree about which separator a given input leads to (Issue #1152).
 *
 * Every dispatcher resolves its target through this seam. Selecting from the raw candidate list
 * instead is a second opinion about which route to set, and the
 * `TargetSelectionSingleEntryTest` allow-list rejects that spelling outright.
 *
 * @since Issue #1152 (SP5 — Goal 1B)
 */
fun BlockInputObservation.chosenTargetName(): String? =
	ReservationTargetPolicy
		.pick(candidateTargets, destinationName, destinationWaitSeconds, destinationReachableVia, plannedVia, tooShortVia)
		?.name
