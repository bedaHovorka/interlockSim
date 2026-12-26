/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim.metrics

import cz.vutbr.fit.interlockSim.ports.RouteEnds
import cz.vutbr.fit.interlockSim.ports.SectionCrossing

/**
 * The R40 count (Issue #1616, owner ruling R40): a passive observer of the kernel's grant, release and occupancy
 * events. It never acts and never changes an outcome; it is fed in simulation-time order, so its figures are
 * deterministic from the replayed state, and an overlap shorter than one control period is counted.
 *
 * **Live route.** A route of a not-enforced pair is live from the event at which one train holds every one of its
 * sections, reserved in the route's travel order, until that train holds none of them any more (released by
 * passage, cancel, expiry or sweep). The kernel grants the blocks of one commit in travel order
 * (`CandidateCommitter` announces its forward blocks in path order), so the order check tells a route from the
 * reverse route over the same sections.
 *
 * **A route of one section** has no order to check, so its direction comes from the sections the same train holds
 * at its ends ([RouteEnds]): it is live when the train holds a section behind its entry end reserved before the
 * route's section (the train came from there), or a section ahead of its exit end reserved after it (the same commit
 * runs on). A route that enters at the edge of the network (no section behind its entry end) is also live when the
 * train holds no section at its exit end reserved before it: it can only have come in from the edge. A train that
 * holds the section with no neighbour inside the network (it started on it) has no known direction, so neither the
 * route nor its reverse is live for it until it reserves a neighbour; such an overlap is not counted.
 *
 * **Occupied section.** A section is occupied from its `OccupancySet` until its `OccupancyCleared`.
 *
 * An episode of a pair starts at the event that makes both parts true and ends at the event that makes one false.
 * Single-threaded: driven by the simulation thread, read on it or after the run.
 *
 * @param routeSections the sections of every route of [notEnforcedPairs], in travel order, by route key
 * @param notEnforcedPairs the not-enforced pairs (`routeA` < `routeB`)
 * @param crossingPairs the crossing section pairs
 * @param routeEnds the sections at the two ends of each route, by route key; read for a route of one section only
 */
internal class ConflictOverlapCounter(
	routeSections: Map<String, List<String>>,
	notEnforcedPairs: List<Pair<String, String>>,
	crossingPairs: List<SectionCrossing>,
	private val routeEnds: Map<String, RouteEnds> = emptyMap()
) : ConflictOverlapSource {
	private val sectionsOfRoute: Map<String, List<String>> =
		notEnforcedPairs
			.flatMap { listOf(it.first, it.second) }
			.distinct()
			.associateWith { routeSections[it].orEmpty() }
			.filterValues { it.isNotEmpty() }

	/** The routes to check when a section is reserved: its own, and every one-section route it is a neighbour of. */
	private val routesOfSection: Map<String, List<String>> =
		sectionsOfRoute.entries
			.flatMap { (route, sections) -> (sections + neighboursOf(route, sections)).distinct().map { it to route } }
			.groupBy({ it.first }, { it.second })

	private val routePairEpisodes =
		EpisodeTracker(
			notEnforcedPairs.filter {
				it.first in sectionsOfRoute &&
					it.second in sectionsOfRoute
			}
		)

	private val sectionPairs = EpisodeTracker(crossingPairs.map { it.firstSectionId to it.secondSectionId })

	/** The train holding each section, with the sequence number of its reservation. */
	private val holder = HashMap<String, Pair<String, Long>>()

	private var nextSequence = 0L

	/** The train each live route is live for. */
	private val liveFor = HashMap<String, String>()

	/** How many occupants each section has. */
	private val occupants = HashMap<String, Int>()

	/** A grant event: [trainId] reserved [sectionId] at [time]. */
	fun onReserved(
		sectionId: String,
		trainId: String,
		time: Double
	) {
		holder[sectionId] = trainId to nextSequence++
		for (route in routesOfSection[sectionId].orEmpty()) {
			if (route !in liveFor && heldInTravelOrder(route, trainId)) {
				liveFor[route] = trainId
				routePairEpisodes.partBecameTrue(route, time)
			}
		}
	}

	/** A release event: [trainId] released [sectionId] at [time]. */
	fun onReleased(
		sectionId: String,
		trainId: String,
		time: Double
	) {
		if (holder[sectionId]?.first == trainId) holder.remove(sectionId)
		for (route in routesOfSection[sectionId].orEmpty()) {
			if (liveFor[route] == trainId && sectionsOfRoute.getValue(route).none { holder[it]?.first == trainId }) {
				liveFor.remove(route)
				routePairEpisodes.partBecameFalse(route, time)
			}
		}
	}

	/** An occupancy event: an occupant entered [sectionId] at [time]. */
	fun onOccupied(
		sectionId: String,
		time: Double
	) {
		val count = (occupants[sectionId] ?: 0) + 1
		occupants[sectionId] = count
		if (count == 1) sectionPairs.partBecameTrue(sectionId, time)
	}

	/** An occupancy event: the occupant left [sectionId] at [time]. */
	fun onCleared(
		sectionId: String,
		time: Double
	) {
		val count = occupants[sectionId] ?: return
		if (count <= 1) {
			occupants.remove(sectionId)
			sectionPairs.partBecameFalse(sectionId, time)
		} else {
			occupants[sectionId] = count - 1
		}
	}

	override fun figures(liveEpisodesAt: Double?): ConflictOverlapFigures =
		ConflictOverlapFigures(routePairEpisodes.episodes(liveEpisodesAt), sectionPairs.episodes(liveEpisodesAt))

	private fun heldInTravelOrder(
		route: String,
		trainId: String
	): Boolean {
		val sequences =
			sectionsOfRoute.getValue(route).map { section ->
				heldBy(section, trainId) ?: return false
			}
		if (sequences.size > 1) return sequences.first() <= sequences.last()
		val own = sequences.single()
		val ends = routeEnds[route] ?: return false
		val heldBefore = { section: String -> heldBy(section, trainId)?.let { it < own } == true }
		val heldAfter = { section: String -> heldBy(section, trainId)?.let { it > own } == true }
		return ends.beforeEntrySectionIds.any(heldBefore) ||
			ends.afterExitSectionIds.any(heldAfter) ||
			(ends.beforeEntrySectionIds.isEmpty() && ends.afterExitSectionIds.none(heldBefore))
	}

	/** The reservation sequence number of [section] when [trainId] holds it. */
	private fun heldBy(
		section: String,
		trainId: String
	): Long? = holder[section]?.takeIf { it.first == trainId }?.second

	private fun neighboursOf(
		route: String,
		sections: List<String>
	): List<String> =
		if (sections.size == 1) {
			routeEnds[route]?.let { it.beforeEntrySectionIds + it.afterExitSectionIds }.orEmpty()
		} else {
			emptyList()
		}

	/** The episodes of a set of pairs whose parts become true and false. */
	private class EpisodeTracker(
		pairs: List<Pair<String, String>>
	) {
		private val pairsOfPart: Map<String, List<Pair<String, String>>> =
			pairs.flatMap { pair -> listOf(pair.first to pair, pair.second to pair) }.groupBy({ it.first }, { it.second })

		private val trueParts = HashSet<String>()

		/** The start time of each open episode, by pair. */
		private val open = HashMap<Pair<String, String>, Double>()

		private val episodesByPair = HashMap<Pair<String, String>, Int>()

		private var longest = 0.0

		fun partBecameTrue(
			part: String,
			time: Double
		) {
			trueParts += part
			for (pair in pairsOfPart[part].orEmpty()) {
				val other = if (pair.first == part) pair.second else pair.first
				if (other in trueParts && pair !in open) {
					open[pair] = time
					episodesByPair[pair] = (episodesByPair[pair] ?: 0) + 1
				}
			}
		}

		fun partBecameFalse(
			part: String,
			time: Double
		) {
			trueParts -= part
			for (pair in pairsOfPart[part].orEmpty()) {
				open.remove(pair)?.let { start -> longest = maxOf(longest, time - start) }
			}
		}

		fun episodes(liveAt: Double?): OverlapEpisodes {
			val stillOpen = liveAt?.let { at -> open.values.maxOfOrNull { at - it } } ?: 0.0
			return OverlapEpisodes(
				episodes = episodesByPair.values.sum(),
				longestEpisodeSeconds = maxOf(longest, stillOpen),
				episodesByPair =
					episodesByPair.entries
						.map { (pair, count) -> "${pair.first}|${pair.second}" to count }
						.sortedBy { it.first }
						.toMap()
			)
		}
	}
}
