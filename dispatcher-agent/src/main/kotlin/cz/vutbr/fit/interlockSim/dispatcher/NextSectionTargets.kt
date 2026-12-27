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

import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.ReservationTargetPolicy
import cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission

/**
 * The next-section rule for a section-hop (Signal) route target (Issue #1378): a train standing at
 * or approaching signal `from` may only be routed to a separator the interlocking lists **one
 * section ahead** of `from` for that train.
 *
 * ## Why
 *
 * The Praha LLM arm asked `request_route Train #2 from=S9 to=S15` five times in a row, although the
 * train stood at `S9` with its own exit `N-Vys-1` free one section ahead. `S15` is the signal at the
 * other end of the same platform track — behind the train. The engine granted the one-block
 * "route" onto the block the train already occupied, and the train never moved again. Signal
 * targets had been left alone by the tool (only InOut targets were checked, #944), so nothing on
 * the live path refused it.
 *
 * ## The rule
 *
 * The rule is [RouteRequestAdmission.admits] in `:core` (Issue #1461): the one target guard, over the
 * same [BlockInputObservation.candidateTargets] the prompt's NEXT SECTION line (`NextHopResolver`) and
 * the rule-based dispatcher read through [ReservationTargetPolicy]. This object is its text adapter:
 * it words the verdict for the model and adds no rule of its own. In short, a `to` not listed one
 * section ahead of `from` for the train is refused (`TARGET_NOT_NEXT_SECTION`: behind the train,
 * sideways, or more than one section away), and since #1461 a listed `to` that does not lead toward
 * the train's own exit is refused while its NEXT SECTION pick does (`TARGET_NOT_TOWARD_OWN_EXIT`).
 * The rule is **inert** whenever no input of the train faces `from` with a candidate list — the
 * empty list means *no comparison is possible*, never *every target is wrong*.
 *
 * ## The text
 *
 * Both refusals reuse one reply. With a pick ([ReservationTargetPolicy.eligibleTarget] — the
 * single NEXT SECTION eligibility, the same one the prompt's NEXT SECTION line uses) it names the
 * exact pair to request instead; without one it lists the sections ahead and asks for no request.
 * The destination refusal always has a pick and returns the pick branch byte for byte (ADR §2.7
 * amendment, #1461): no model-facing text changes. The pick is `null` when no input is eligible,
 * including the Issue #1244 case of a train awaiting a route extension whose pick is the end of the
 * route it already holds (naming that end would re-grant the held route). The pick does not follow
 * `NextHopResolver.resolveAll`'s same-tick dedup, so it may name a hop the prompt shows as
 * ClaimedByAnotherTrain this tick. That costs one turn, not a stall: the engine answers the
 * follow-up request, and the refusal comes back as an outcome the model can act on.
 *
 * `TRAIN_DWELLING` (Issue #1590): a train on its planned stop gets no route beyond its departure signal before
 * its ready second; the reply says so and asks for no request. The callers run [dwellingDenial] **before** the
 * scope and target filters below, which skip InOut targets and EndToEnd requests: a dwelling train must not
 * get its own exit reserved ahead of time, and the #944 destination rule passes for exactly that request.
 *
 * `HOLDING_FOR_OWN_EXIT` (another exit while the train waits for its own) concerns an InOut target,
 * which both callers leave to the #944 destination rule, so neither shows it to a model; it gets
 * its own sentence here for completeness. Its Issue #1655 form concerns a Signal target and is shown: a planned
 * train whose station tracks toward its own exit are all busy waits for one, so a track that cannot reach the exit
 * is refused, and the reply names the busy tracks and asks for no request. (A direct reader of
 * [RouteRequestAdmission.admits], such as a V2 `set_route` tool, can also refuse an InOut target through this
 * verdict; the live callers never hand one in.)
 *
 * One shared entry point so the live tool (`RequestRouteTool`) and the reference validator
 * ([ActionValidator]) cannot drift apart — both emit the text of [refusal] verbatim.
 */
object NextSectionTargets {
	/**
	 * The typed refusal of a Signal target, its [Denial.detail] the model-facing text, or `null` when
	 * the request passes or the rule is inert. The verdict is [RouteRequestAdmission.admits]'s.
	 *
	 * @param inner Inner block inputs; searched before [outer] — the fixed order the shell produces
	 *   them in.
	 * @param outer Outer block inputs.
	 */
	fun refusalDenial(
		inner: List<BlockInputObservation>,
		outer: List<BlockInputObservation>,
		trainId: String,
		from: String,
		to: String
	): Denial.Plain? {
		val refused = RouteRequestAdmission.admits(inner, outer, trainId, from, to) ?: return null
		val text =
			when (refused.denial.code) {
				DenialCode.HOLDING_FOR_OWN_EXIT -> {
					if (refused.heldForReachingTrack) {
						// Issue #1655: a planned train waits for a station track toward its exit (the alternatives).
						reachingTrackMessage(trainId, from, to, refused.denial.alternatives)
					} else {
						holdingMessage(trainId, from, to, refused.denial.alternatives.firstOrNull())
					}
				}

				// Issue #1590: the planned dwell; the core detail names the ready second once known.
				DenialCode.TRAIN_DWELLING -> {
					dwellingMessage(trainId, from, to, refused.denial.detail)
				}

				else -> {
					message(trainId, from, to, pick = refused.pick, ahead = refused.ahead)
				}
			}
		return refused.denial.copy(detail = text)
	}

	/**
	 * The dwell-only refusal of a request whose target kind or scope the callers' filters would otherwise skip
	 * (Issue #1590, Copilot review round): an InOut exit target, and an EndToEnd request — a dwelling train
	 * could ask for its own exit InOut and reserve ahead of its track before its ready second, and neither
	 * [refusalDenial] (which the filters short-circuit) nor the #944 destination rule (which passes for the
	 * train's own exit) refuses it. Verdict 1a of the rule itself: [RouteRequestAdmission.dwellingRefusal].
	 * Inert when no input of the train faces `from` flagged as awaiting its planned departure, so the callers
	 * fall through to their own rules.
	 */
	fun dwellingDenial(
		inner: List<BlockInputObservation>,
		outer: List<BlockInputObservation>,
		trainId: String,
		from: String,
		to: String
	): Denial.Plain? {
		val refused = RouteRequestAdmission.dwellingRefusal(inner, outer, trainId, from, to) ?: return null
		return refused.denial.copy(detail = dwellingMessage(trainId, from, to, refused.denial.detail))
	}

	/**
	 * The model-facing refusal text for a refused Signal target, or `null` when the request passes or
	 * the rule is inert ([refusalDenial]'s detail). The two layers emit this text verbatim, so they
	 * can no longer drift apart.
	 */
	fun refusal(
		inner: List<BlockInputObservation>,
		outer: List<BlockInputObservation>,
		trainId: String,
		from: String,
		to: String
	): String? = refusalDenial(inner, outer, trainId, from, to)?.detail

	/**
	 * Builds the refusal text. With a [pick], the head plus the exact pair to request instead and
	 * the no-retry instruction; without one, the head plus the no-request instruction over the
	 * sorted sections ahead.
	 */
	private fun message(
		trainId: String,
		from: String,
		to: String,
		pick: String?,
		ahead: List<String>
	): String {
		val head =
			"Train '$trainId' cannot go from '$from' to '$to': '$to' is not the next section ahead of the " +
				"train at '$from'."
		return if (pick != null) {
			"$head Its NEXT SECTION is from '$from' to '$pick'. Request exactly fromEndpointName='$from', " +
				"toEndpointName='$pick'. Do not retry '$to'."
		} else {
			"$head No section ahead of '$from' can be reserved right now (sections ahead: " +
				ahead.joinToString(", ") { "'$it'" } +
				"). Make no route request for this train this tick."
		}
	}

	/**
	 * The Issue #1655 `HOLDING_FOR_OWN_EXIT` sentence: the train waits for a station track from which its own exit is
	 * reachable ([reaching], all held right now), and [to] cannot reach it.
	 */
	private fun reachingTrackMessage(
		trainId: String,
		from: String,
		to: String,
		reaching: List<String>
	): String =
		"Train '$trainId' cannot go from '$from' to '$to': it is waiting for a station track from which its own exit " +
			"is reachable (${reaching.joinToString(", ") { "'$it'" }} are held right now), " +
			"and '$to' cannot reach it. Make no route request for this train this tick."

	/** The `HOLDING_FOR_OWN_EXIT` sentence for another exit; no live caller shows it (see this object's KDoc). */
	private fun holdingMessage(
		trainId: String,
		from: String,
		to: String,
		ownExit: String?
	): String =
		"Train '$trainId' cannot go from '$from' to '$to': it is waiting for its own exit '$ownExit', " +
			"which is held right now (up to ${ReservationTargetPolicy.OWN_EXIT_WAIT_BOUND_SECONDS.toInt()} s). " +
			"Make no route request for this train this tick."

	/** The `TRAIN_DWELLING` sentence: one wording for the full rule and the dwell-only denial (Issue #1590). */
	private fun dwellingMessage(
		trainId: String,
		from: String,
		to: String,
		coreDetail: String
	): String =
		"Train '$trainId' cannot go from '$from' to '$to' yet: $coreDetail. " +
			"Make no route request for this train until it is ready to depart."
}
