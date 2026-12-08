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

import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import io.github.oshai.kotlinlogging.KotlinLogging

private val toolDrivenLogger = KotlinLogging.logger {}

/**
 * What the actuator answered when [applyToolDrivenToActuator] applied one of the four
 * tool-driven [DispatchDecision] subtypes, handed to that function's `onOutcome` callback.
 *
 * The asynchronous applier (`:dispatcher-agent`'s `DispatchDecisionApplier`) maps it to its own
 * observation outcome (`AppliedOutcome`), which `:core` cannot name — hence this core-level type.
 *
 * @since Issue #960
 */
sealed interface ToolDrivenOutcome {
	/** [DispatchDecision.SetSignalAspect]: [applied] is the [NetworkActuatorPort.setSignalAspect] result. */
	data class SignalSet(
		val applied: Boolean
	) : ToolDrivenOutcome

	/** [DispatchDecision.SetSwitchPosition]: [applied] is the [NetworkActuatorPort.setSwitchPosition] result. */
	data class SwitchSet(
		val applied: Boolean
	) : ToolDrivenOutcome

	/** [DispatchDecision.ReleaseRoute]: the [NetworkActuatorPort.releaseRouteDetailed] result. */
	data class RouteReleased(
		val release: RouteRelease
	) : ToolDrivenOutcome

	/** [DispatchDecision.RequestRoute]: the [NetworkActuatorPort.requestRoute] result. */
	data class RouteRequested(
		val result: RouteRequestResult
	) : ToolDrivenOutcome
}

/**
 * Applies one of the four SP1.7 tool-driven [DispatchDecision] subtypes
 * ([SetSignalAspect], [SetSwitchPosition], [ReleaseRoute], [RequestRoute]) to an
 * actuator port — the single source of truth for their actuator call + logging.
 *
 * ## Why this exists (SP1.7, Issue #774 follow-up)
 *
 * Before this helper, the four tool-driven branches were copy-pasted between the
 * asynchronous applier (`:dispatcher-agent`'s `DispatchDecisionApplier`) and the
 * synchronous wiring ([wireSynchronousDispatcher] / [applyDecision] in `:core`).
 * That duplication was the exact hazard that let the first SP1.7 commit add the four
 * subtypes to one call site and miss the other, breaking `:core` compilation until a
 * follow-up fix. Both consumers now delegate to this function, so a future subtype
 * addition only touches this file (plus the call-site `when` branches, which the
 * compiler enforces via the exhaustive `when` in `DispatchDecisionApplier.applyDecision`).
 *
 * ## Scope
 *
 * Only the four tool-driven subtypes are handled here. [DispatchDecision.ApproveTrain]
 * and [DispatchDecision.ReservePath] stay per-call-site: the asynchronous applier owns
 * a duplicate-suppression guard ([DispatchDecisionApplier] `appliedReservations`) and
 * counter callbacks (`onBlockTransition` / `onFailedReservation`) that the synchronous
 * wiring intentionally omits (its decide-and-apply-in-one-tick model makes the
 * duplicate-decision race impossible by construction — see [wireSynchronousDispatcher]
 * KDoc). Those divergences are real, so `ReservePath`/`ApproveTrain` are not shared.
 *
 * ## Threading
 *
 * Must be called on the kDisco simulation thread — both call sites do
 * ([DispatchDecisionApplier.onControlStep] drains the queue on the sim thread;
 * [wireSynchronousDispatcher]'s control-step listener runs inline on the sim thread).
 *
 * @param actuator The actuator port to apply the decision through.
 * @param logPrefix Short prefix identifying the call site, included in every log line
 *   so the two consumers are distinguishable in logs (e.g. `"wireSynchronousDispatcher"`,
 *   `"DispatchDecisionApplier"`).
 * @param onOutcome Receives what the actuator answered, exactly once per applied decision and
 *   after the decision's log lines; never called for the non-tool subtypes, which throw. The
 *   synchronous wiring keeps the no-op default; the asynchronous applier builds its
 *   observation outcome from it (Issue #960).
 * @since Issue #774 (SP1.7 — Goal 10 threading contract); helper extracted to remove
 *   the cross-path duplication surfaced by the SP1.7 code review.
 */
fun DispatchDecision.applyToolDrivenToActuator(
	actuator: NetworkActuatorPort,
	logPrefix: String,
	onOutcome: (ToolDrivenOutcome) -> Unit = {}
) {
	// Exhaustive `when` *expression* over the sealed DispatchDecision — the compiler
	// enforces coverage, so adding a future subtype fails to compile here until it
	// is handled. The non-tool-driven subtypes must never reach this helper (the
	// caller handles them); reaching them is a programming error.
	when (this) {
		is DispatchDecision.SetSignalAspect -> {
			toolDrivenLogger.debug {
				"$logPrefix: applying SetSignalAspect semaphoreName=$semaphoreName, signal=$signal" +
					rationale.toRationaleLogSuffix()
			}
			val success = actuator.setSignalAspect(semaphoreName, signal, trainName)
			if (!success) {
				toolDrivenLogger.warn {
					"$logPrefix: SetSignalAspect semaphore '$semaphoreName' does not exist or is constant — " +
						"signal $signal not applied"
				}
			}
			onOutcome(ToolDrivenOutcome.SignalSet(success))
		}
		is DispatchDecision.SetSwitchPosition -> {
			toolDrivenLogger.debug {
				"$logPrefix: applying SetSwitchPosition switchName=$switchName, position=$position" +
					rationale.toRationaleLogSuffix()
			}
			val success = actuator.setSwitchPosition(switchName, position)
			if (!success) {
				toolDrivenLogger.warn {
					"$logPrefix: SetSwitchPosition switch '$switchName' does not exist or is locked — " +
						"position $position not applied"
				}
			}
			onOutcome(ToolDrivenOutcome.SwitchSet(success))
		}
		is DispatchDecision.ReleaseRoute -> {
			toolDrivenLogger.debug {
				"$logPrefix: applying ReleaseRoute trainName=$trainName" +
					rationale.toRationaleLogSuffix()
			}
			val release = actuator.releaseRouteDetailed(trainName)
			logRouteRelease(logPrefix, trainName, release)
			onOutcome(ToolDrivenOutcome.RouteReleased(release))
		}
		is DispatchDecision.RequestRoute -> {
			toolDrivenLogger.debug {
				"$logPrefix: applying RequestRoute trainName=$trainName, from=$fromEndpointName, to=$toEndpointName" +
					rationale.toRationaleLogSuffix()
			}
			onOutcome(ToolDrivenOutcome.RouteRequested(requestRouteAndLog(actuator, logPrefix)))
		}
		DispatchDecision.NoAction,
		is DispatchDecision.ApproveTrain,
		is DispatchDecision.ReservePath,
		is DispatchDecision.HoldTrain ->
			error(
				"applyToolDrivenToActuator must not be called for $this — " +
					"ApproveTrain/ReservePath/NoAction/HoldTrain are handled by the caller, not this helper."
			)
	}
}

/**
 * Sends this RequestRoute through [actuator], logs the result and returns it. Named for the side
 * effect (review thread on PR #1082): the old name `nothing` read like a no-op, but this helper
 * does perform the route request.
 */
private fun DispatchDecision.RequestRoute.requestRouteAndLog(
	actuator: NetworkActuatorPort,
	logPrefix: String
): RouteRequestResult {
	val result = actuator.requestRoute(trainName, fromEndpointName, toEndpointName)
	logRequestRouteResult(logPrefix, trainName, fromEndpointName, toEndpointName, result)
	return result
}

/**
 * Logs what a V1 route request ([DispatchDecision.RequestRoute], or the low-level `RequestTrainRoute` it
 * translates to since Issue #1480) for [trainName] from [fromEndpointName] to [toEndpointName] got: debug for
 * a grant, warn for each refusal. The single source of these lines for both the decision helper and the
 * appliers that commit through the translator.
 */
fun logRequestRouteResult(
	logPrefix: String,
	trainName: String,
	fromEndpointName: String,
	toEndpointName: String,
	result: RouteRequestResult
) {
	// Exhaustive `when` over the sealed RouteRequestResult — the compiler enforces coverage,
	// so a future subtype fails to compile here until it is handled.
	//
	// Design note: a successful RequestRoute does NOT bump the block-transition counter
	// (unlike ReservePath, whose `Reserved` branch calls incrementBlockTransition /
	// onBlockTransition at the call site). The counter is test-observability only (#365);
	// trains navigate the reserved route via PathReservationRegistry, not the counter.
	// See DispatchDecision.RequestRoute KDoc for the full rationale.
	when (result) {
		is RouteRequestResult.Reserved ->
			toolDrivenLogger.debug {
				"$logPrefix: RequestRoute reserved ${result.blocksCount} block(s) for $trainName"
			}

		is RouteRequestResult.AllPathsBlocked ->
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute all paths blocked for $trainName " +
					"($fromEndpointName → $toEndpointName); attempted: ${result.attemptedPaths}"
			}

		is RouteRequestResult.Conflict ->
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute conflict for $trainName — " +
					"block '${result.blockName ?: "unnamed"}' owned by '${result.existingOwner}'"
			}

		// Issue #1464: an over-budget search has the outcome of no route.
		is RouteRequestResult.NoRouteExists,
		is RouteRequestResult.RouteSearchInconclusive ->
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute no route exists $fromEndpointName → $toEndpointName for $trainName"
			}

		is RouteRequestResult.UnresolvedEndpoint ->
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute unresolved endpoint '${result.endpointName}' for $trainName " +
					"($fromEndpointName → $toEndpointName)"
			}

		is RouteRequestResult.OriginNotContiguous ->
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute origin not contiguous for $trainName — ${result.reason}"
			}

		is RouteRequestResult.GeometricallyImpossible ->
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute geometrically impossible for $trainName — ${result.reason}"
			}

		is RouteRequestResult.DivergesFromHeldRoute ->
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute diverges from the held route for $trainName " +
					"(held target ${result.heldTarget}) — ${result.reason}"
			}

		is RouteRequestResult.UnknownTrain ->
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute for unknown train '${result.trainName}' " +
					"($fromEndpointName → $toEndpointName): neither approved nor queued"
			}

		// Issue #1465: a stale plan; this applier passes no precondition today.
		is RouteRequestResult.PreconditionChanged ->
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute precondition changed for $trainName — ${result.denial.detail}"
			}
	}
}

/**
 * Logs what a by-train release of [trainName] ([DispatchDecision.ReleaseRoute], or the low-level
 * `ReleaseTrainRoutes` it translates to since Issue #1480) got: a refusal, a partial (deferred) release, or
 * a no-op. The single source of these lines for both the decision helper and the translator path.
 */
fun logRouteRelease(
	logPrefix: String,
	trainName: String,
	release: RouteRelease
) {
	val released = release.anyReleased
	val refused = release.refused
	if (refused != null) {
		// Issue #1258: a refusal changed nothing and a repeat changes nothing until the train moves,
		// so it is not reported as a partial release.
		toolDrivenLogger.info {
			"$logPrefix: ReleaseRoute train '$trainName' refused (${refused.code}): ${refused.detail}"
		}
	} else if (release.deferred) {
		toolDrivenLogger.info {
			"$logPrefix: ReleaseRoute train '$trainName' only partly released -- approach locking kept " +
				"${release.deferredBlockIds.joinToString(", ")} reserved (Issue #1050)"
		}
	}
	if (!released) {
		toolDrivenLogger.debug {
			"$logPrefix: ReleaseRoute train '$trainName' held no reservation (no-op)"
		}
	}
}
