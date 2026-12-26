/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.BlockedCandidate
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult
import cz.vutbr.fit.interlockSim.context.navigation.PreconditionChange
import cz.vutbr.fit.interlockSim.context.navigation.PreconditionChangeKind
import cz.vutbr.fit.interlockSim.context.navigation.RouteChainRelease
import cz.vutbr.fit.interlockSim.context.navigation.separatorLabel
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.ports.denial.BlockedCandidateView
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.GeometricReason
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * The **one** mapping across the kernel → port boundary (Issue #968, owner ruling D7; Issue #1464 merged
 * the former `toRouteResponse` and `classifyDenial` into it, SP3.1 #1456 Q8): turns a [ReservationResult]
 * into the [RouteRequestResult] that the one body of [DefaultNetworkActuatorPort.requestRoute] returns,
 * with the typed [Denial] of [toDenial].
 *
 * The `when` is exhaustive with no `else`, so a new [ReservationResult] subtype is a compile error here
 * rather than a silent collapse (the defect Issue #834 task alpha-7a fixed). Each arm logs the two lines
 * the former chain logged, unchanged, because operators grep them.
 *
 * @param trainName        The requesting train, for the log lines only.
 * @param fromEndpointName The requested origin, as the caller named it.
 * @param toEndpointName   The requested target, as the caller named it.
 * @since Issue #968; merged in Issue #1464
 */
internal fun ReservationResult.toRouteRequestResult(
	trainName: String,
	fromEndpointName: String,
	toEndpointName: String
): RouteRequestResult {
	// Read only in the refusal arms; a refusal always has a denial.
	val denial by lazy(LazyThreadSafetyMode.NONE) {
		checkNotNull(toDenial(fromEndpointName, toEndpointName)) { "A refusal without a denial: $this" }
	}
	return when (this) {
		is ReservationResult.Success -> {
			// Every physically reserved block counts, even if unnamed: blocksCount is what the dispatcher
			// and the tool caller observe.
			logger.info {
				"Route GRANTED (by endpoints) for trainId=$trainName: " +
					"${reservedBlocks.size} blocks reserved ($fromEndpointName → $toEndpointName)"
			}
			RouteRequestResult.Reserved(trainName = trainName, blocksCount = reservedBlocks.size)
		}

		is ReservationResult.NoPathExists -> {
			logger.info {
				"Route DENIED for trainId=$trainName: no path exists $fromEndpointName → $toEndpointName"
			}
			logger.debug { "requestRoute: no switch-legal route $fromEndpointName → $toEndpointName" }
			RouteRequestResult.NoRouteExists(fromEndpointName, toEndpointName, denial)
		}

		is ReservationResult.RouteSearchInconclusive -> {
			logger.info {
				"Route DENIED for trainId=$trainName: route search inconclusive $fromEndpointName → " +
					"$toEndpointName ($expandedNodes expanded nodes, budget $nodeBudget)"
			}
			logger.warn {
				"requestRoute: route search inconclusive for $trainName " +
					"($fromEndpointName → $toEndpointName): ${denial.detail}"
			}
			RouteRequestResult.RouteSearchInconclusive(fromEndpointName, toEndpointName, denial)
		}

		is ReservationResult.AllPathsBlocked -> {
			logger.info {
				"Route DENIED for trainId=$trainName: all paths blocked " +
					"(attempts: $attemptedPaths, $fromEndpointName → $toEndpointName)"
			}
			logger.debug {
				"requestRoute: all paths blocked $fromEndpointName → $toEndpointName " +
					"(attempted: $attemptedPaths)"
			}
			RouteRequestResult.AllPathsBlocked(attemptedPaths, denial)
		}

		is ReservationResult.Conflict -> {
			logger.info {
				"Route DENIED for trainId=$trainName: conflict at block ${conflictingBlock.name ?: "?"} " +
					"(train $existingOwner)"
			}
			logger.warn {
				"requestRoute: conflict reserving $fromEndpointName → $toEndpointName for " +
					"$trainName — block '${conflictingBlock.name ?: "unnamed"}' " +
					"owned by '$existingOwner'"
			}
			// The block's REAL name (null when unnamed), not the "?" placeholder of the prose.
			RouteRequestResult.Conflict(conflictingBlock.name, existingOwner, denial)
		}

		is ReservationResult.NonContiguousStart -> {
			// Issue #893 (task A-R1b): the reason names the origin and the legal alternatives and is
			// forwarded verbatim; the agent prompt renders it unchanged.
			logger.info {
				"Route DENIED for trainId=$trainName: non-contiguous origin ($fromEndpointName): $reason"
			}
			logger.warn {
				"requestRoute: non-contiguous origin for $trainName " +
					"($fromEndpointName → $toEndpointName): $reason"
			}
			RouteRequestResult.OriginNotContiguous(fromEndpointName, reason, denial)
		}

		is ReservationResult.GeometricallyImpossible -> {
			// Issue #903: a permanent impossibility, not ordinary contention, excluded from the
			// contention bucket.
			logger.info {
				"Route DENIED for trainId=$trainName: geometrically impossible " +
					"($fromEndpointName → $toEndpointName): $reason"
			}
			logger.warn {
				"requestRoute: geometrically impossible route for $trainName " +
					"($fromEndpointName → $toEndpointName): $reason"
			}
			RouteRequestResult.GeometricallyImpossible(reason, denial)
		}

		is ReservationResult.DivergesFromHeldRoute -> {
			// Issue #1066: nothing was mutated and no block was busy, so not AllPathsBlocked.
			logger.info { "Route DENIED for trainId=$trainName: diverges from held route: $reason" }
			logger.warn {
				"requestRoute: route diverges from the held route for $trainName " +
					"($fromEndpointName → $toEndpointName): $reason"
			}
			RouteRequestResult.DivergesFromHeldRoute(heldTarget, reason, denial)
		}

		is ReservationResult.PreconditionChanged -> {
			// Issue #1465: a stale plan, refused at the drain before anything was touched. The kernel
			// logged its own INFO line; this is the port's summary.
			logger.info {
				"Route DENIED for trainId=$trainName: precondition changed " +
					"($fromEndpointName → $toEndpointName): $reason"
			}
			RouteRequestResult.PreconditionChanged(
				trainName,
				fromEndpointName,
				toEndpointName,
				snapshotTick,
				drainTick,
				denial
			)
		}
	}
}

/**
 * The typed [Denial] of a kernel refusal (#1463 Q2, Issue #1464); `null` for
 * [ReservationResult.Success]. Exhaustive with no `else`. Every list keeps the kernel's deterministic
 * order: candidates in candidate order, a candidate's blocks in scan order before its switch claims, the
 * blocking trains first seen first.
 *
 * Each [Denial.detail] is the text the port reported before Issue #1464, byte for byte: the port's own
 * wording for `NO_ROUTE_EXISTS`, `ALL_PATHS_BLOCKED` and `CONFLICT`, the kernel reason for the others.
 *
 * @param fromEndpointName The requested origin, as the caller named it.
 * @param toEndpointName   The requested target, as the caller named it.
 */
internal fun ReservationResult.toDenial(
	fromEndpointName: String,
	toEndpointName: String
): Denial? =
	when (this) {
		is ReservationResult.Success -> {
			null
		}

		is ReservationResult.NoPathExists -> {
			Denial.Plain(
				DenialCode.NO_ROUTE_EXISTS,
				"No path exists: $fromEndpointName → $toEndpointName",
				alternatives = alternatives
			)
		}

		is ReservationResult.RouteSearchInconclusive -> {
			Denial.Plain(
				DenialCode.ROUTE_SEARCH_INCONCLUSIVE,
				"Route search $fromEndpointName → $toEndpointName stopped after $expandedNodes expanded nodes " +
					"(budget $nodeBudget); no answer about the pair",
				alternatives = alternatives
			)
		}

		is ReservationResult.AllPathsBlocked -> {
			allPathsBlockedDenial(this, fromEndpointName, toEndpointName)
		}

		is ReservationResult.Conflict -> {
			Denial.Contention(
				DenialCode.CONFLICT,
				"Block ${conflictingBlock.name ?: "?"} occupied by train $existingOwner",
				blockedBy = listOf(existingOwner),
				conflictAt =
					ConflictElement(ConflictKind.BLOCK, BlockIdentity.stableBlockId(conflictingBlock), existingOwner)
			)
		}

		is ReservationResult.NonContiguousStart -> {
			Denial.Plain(DenialCode.ORIGIN_NOT_CONTIGUOUS, reason, alternatives = legalStarts)
		}

		is ReservationResult.GeometricallyImpossible -> {
			Denial.Geometric(
				DenialCode.GEOMETRICALLY_IMPOSSIBLE,
				reason,
				conflictAt = failure.element?.let { ConflictElement(conflictKindOf(failure.reason), it) },
				alternatives = failure.alternatives,
				reason = failure.reason,
				candidateIndex = failure.candidateIndex,
				count = count
			)
		}

		is ReservationResult.DivergesFromHeldRoute -> {
			Denial.Plain(
				DenialCode.DIVERGES_FROM_HELD_ROUTE,
				reason,
				conflictAt = ConflictElement(ConflictKind.ROUTE_END, heldTarget),
				alternatives = listOf(heldTarget)
			)
		}

		is ReservationResult.PreconditionChanged -> {
			Denial.PreconditionChanged(
				DenialCode.PRECONDITION_CHANGED,
				reason,
				blockedBy = listOfNotNull(change.holder),
				conflictAt = conflictElementOf(change),
				n = snapshotTick,
				d = drainTick
			)
		}
	}

/**
 * The changed element of a precondition refusal (Issue #1465): the origin as an endpoint, a section by its
 * sectionId ([ConflictKind.SECTION], never a stable block id), a switch with its positions, the route by
 * its routeKey.
 */
private fun conflictElementOf(change: PreconditionChange): ConflictElement =
	when (change.kind) {
		PreconditionChangeKind.ORIGIN -> {
			ConflictElement(ConflictKind.ENDPOINT, change.name)
		}

		PreconditionChangeKind.SECTION -> {
			ConflictElement(ConflictKind.SECTION, change.name, change.holder)
		}

		PreconditionChangeKind.SWITCH -> {
			ConflictElement(ConflictKind.SWITCH, change.name, change.holder, change.held, change.required)
		}

		PreconditionChangeKind.ROUTE -> {
			ConflictElement(ConflictKind.ROUTE, change.name)
		}
	}

/**
 * The `ALL_PATHS_BLOCKED` denial: one [BlockedCandidateView] per blocked candidate, its blocks (by
 * stable block id) before its switch claims (with the held and, when known, the required position).
 * `conflictAt` is the first blocker of the lowest-index candidate; `blockedBy` the blocking trains,
 * first seen first. An empty `blockedBy` (`reservePathToAnyNextSemaphore`) gives no candidates and no
 * `conflictAt`. The detail here carries the endpoint names -- this rendering is the log/denial face;
 * the leaf's own hand-built default ([RouteRequestResult.AllPathsBlocked]) deliberately carries the
 * shorter attempts-only form, so the two shapes are deliberate, not drift.
 */
private fun allPathsBlockedDenial(
	result: ReservationResult.AllPathsBlocked,
	fromEndpointName: String,
	toEndpointName: String
): Denial.Contention {
	val candidates = result.blockedBy.map(::candidateView)
	return Denial.Contention(
		DenialCode.ALL_PATHS_BLOCKED,
		"All paths blocked ($fromEndpointName → $toEndpointName, attempts: ${result.attemptedPaths})",
		blockedBy = result.blockingTrains.toList(),
		conflictAt = candidates.minByOrNull { it.candidateIndex }?.blockers?.firstOrNull(),
		candidates = candidates
	)
}

private fun candidateView(candidate: BlockedCandidate): BlockedCandidateView {
	val blocks =
		candidate.blockedBlocks.map { (block, holder) ->
			ConflictElement(ConflictKind.BLOCK, BlockIdentity.stableBlockId(block), holder)
		}
	val switches =
		candidate.lockedSwitches.map { (switch, holder) ->
			val position = candidate.lockedSwitchPositions[switch]
			ConflictElement(
				ConflictKind.SWITCH,
				switch.staticRef.getName(),
				holder,
				held = position?.held,
				required = position?.required
			)
		}
	return BlockedCandidateView(candidate.candidateIndex, blocks + switches)
}

/** The kind of element a [GeometricReason] names: a switch for a non-oriented endpoint, else a signal. */
private fun conflictKindOf(reason: GeometricReason): ConflictKind =
	when (reason) {
		GeometricReason.NON_ORIENTED_ORIGIN,
		GeometricReason.NON_ORIENTED_END,
		GeometricReason.UNCONFIGURABLE_SWITCH -> ConflictKind.SWITCH

		GeometricReason.REAR_FACING_START,
		GeometricReason.REAR_FACING_END -> ConflictKind.SIGNAL
	}

/**
 * The refusal for an endpoint name that does not resolve to an InOut or a Semaphore of this network.
 * No reservation is attempted, so there is no candidate-path count and no owning train to report:
 * classifying it as contention would invent a count that does not exist (Issue #834), and reporting it
 * as no route would claim a topology search that never ran (Issue #973).
 *
 * Built by the one body of [DefaultNetworkActuatorPort.requestRoute] for either endpoint.
 */
internal fun unresolvedEndpointResult(
	trainName: String,
	fromEndpointName: String,
	toEndpointName: String,
	endpointName: String
): RouteRequestResult.UnresolvedEndpoint {
	val result = RouteRequestResult.UnresolvedEndpoint(endpointName)
	logger.warn {
		"requestRoute: unresolved endpoint '$endpointName' for $trainName " +
			"($fromEndpointName → $toEndpointName): ${result.denial.detail}"
	}
	return result
}

/**
 * The `RELEASE_REFUSED` denial of a refused route release (Issue #1258, #1463 Q4): `PathRelease.refused`, built by
 * [DefaultNetworkActuatorPort.releaseRouteDetailed]. [refusedAt] is the switch or rear-facing signal right after
 * the blocks the train stands on, where the route cannot be cut; `null` (no `conflictAt`) when the kernel found
 * no unambiguous cut point.
 */
internal fun releaseRefusedDenial(
	trainName: String,
	refusedAt: DynamicPathSeparator?
): Denial.Plain {
	val conflictAt = refusalConflictAt(refusedAt)
	val at = conflictAt?.let { " (at ${it.name})" }.orEmpty()
	return Denial.Plain(
		DenialCode.RELEASE_REFUSED,
		"Route release of '$trainName' refused: the route cannot be cut right after the block(s) the train " +
			"stands on$at, so nothing was freed and no signal was reset; this clears only when the train moves",
		conflictAt = conflictAt
	)
}

/** The switch or signal a refused release cannot cut at, as a [ConflictElement]; `null` for anything else. */
private fun refusalConflictAt(refusedAt: DynamicPathSeparator?): ConflictElement? =
	when (refusedAt) {
		is DynamicRailSwitch -> ConflictElement(ConflictKind.SWITCH, refusedAt.name)

		is DynamicRailSemaphore -> ConflictElement(ConflictKind.SIGNAL, refusedAt.name)

		// The remaining DynamicPathSeparator implementor, a DynamicInOut, can never be the boundary a
		// trim refused for: a PathInfo ends at its target InOut, so only the two arms above name one.
		else -> null
	}

/**
 * The `RELEASE_REFUSED` denial of a refused release by route id (Issue #1469 PR-B, ruling R3.2): the train's
 * route cannot be cut back to the start of route [routeId] ([RouteChainRelease.release]'s `refusedAt`), so
 * nothing changed.
 */
internal fun routeReleaseRefusedDenial(
	routeId: String,
	chain: RouteChainRelease
): Denial.Plain {
	val refusedAt = chain.release.refusedAt
	val fromName = refusedAt?.let(::separatorLabel) ?: "its start"
	return Denial.Plain(
		DenialCode.RELEASE_REFUSED,
		"Release of route $routeId refused: the route held by '${chain.trainId}' cannot be cut back to $fromName; " +
			"nothing changed",
		conflictAt = refusalConflictAt(refusedAt)
	)
}
