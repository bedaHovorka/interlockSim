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

import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import io.github.oshai.kotlinlogging.KotlinLogging

private val toolDrivenLogger = KotlinLogging.logger {}

// The log lines of the V1 route commands at the drain, shared by the synchronous wiring and the agent stack's applier.
// The tool-driven decision subtypes of SP1.7 (Issue #774) and their shared actuator helper retired with the decision
// type (Issue #1634): every arm carries its commands out through the translator and the low-level executor. The file
// keeps its name so its logger keeps its name (`logback-sweep.xml` sets its level).

/**
 * Logs what a V1 route request (`HighLevelCommand.RequestRoute`, translated to the low-level `RequestTrainRoute`
 * since Issue #1480) for [trainName] from [fromEndpointName] to [toEndpointName] got: debug for a grant, warn for
 * each refusal. The single source of these lines for every applier that commits through the translator.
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
	// See the RequestRoute branch of DispatchDecisionApplier.applyCommand for the full rationale.
	when (result) {
		is RouteRequestResult.Reserved -> {
			toolDrivenLogger.debug {
				"$logPrefix: RequestRoute reserved ${result.blocksCount} block(s) for $trainName"
			}
		}

		is RouteRequestResult.AllPathsBlocked -> {
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute all paths blocked for $trainName " +
					"($fromEndpointName → $toEndpointName); attempted: ${result.attemptedPaths}"
			}
		}

		is RouteRequestResult.Conflict -> {
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute conflict for $trainName — " +
					"block '${result.blockName ?: "unnamed"}' owned by '${result.existingOwner}'"
			}
		}

		// Issue #1464: an over-budget search has the outcome of no route.
		is RouteRequestResult.NoRouteExists,
		is RouteRequestResult.RouteSearchInconclusive -> {
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute no route exists $fromEndpointName → $toEndpointName for $trainName"
			}
		}

		is RouteRequestResult.UnresolvedEndpoint -> {
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute unresolved endpoint '${result.endpointName}' for $trainName " +
					"($fromEndpointName → $toEndpointName)"
			}
		}

		is RouteRequestResult.OriginNotContiguous -> {
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute origin not contiguous for $trainName — ${result.reason}"
			}
		}

		is RouteRequestResult.GeometricallyImpossible -> {
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute geometrically impossible for $trainName — ${result.reason}"
			}
		}

		is RouteRequestResult.DivergesFromHeldRoute -> {
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute diverges from the held route for $trainName " +
					"(held target ${result.heldTarget}) — ${result.reason}"
			}
		}

		is RouteRequestResult.UnknownTrain -> {
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute for unknown train '${result.trainName}' " +
					"($fromEndpointName → $toEndpointName): neither approved nor queued"
			}
		}

		// Issue #1465: a stale plan; this applier passes no precondition today.
		is RouteRequestResult.PreconditionChanged -> {
			toolDrivenLogger.warn {
				"$logPrefix: RequestRoute precondition changed for $trainName — ${result.denial.detail}"
			}
		}
	}
}

/**
 * Logs what a by-train release of [trainName] (`HighLevelCommand.CancelTrainRoutes`, translated to the low-level
 * `ReleaseTrainRoutes` since Issue #1480) got: a refusal, a partial (deferred) release, or a no-op. The single
 * source of these lines for every applier that commits through the translator.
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
