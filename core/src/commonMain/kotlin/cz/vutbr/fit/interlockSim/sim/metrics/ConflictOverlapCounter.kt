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
 * reverse route over the same sections; a route of one section has no order to check.
 *
 * **Occupied section.** A section is occupied from its `OccupancySet` until its `OccupancyCleared`.
 *
 * An episode of a pair starts at the event that makes both parts true and ends at the event that makes one false.
 * Single-threaded: driven by the simulation thread, read on it or after the run.
 *
 * @param routeSections the sections of every route of [notEnforcedPairs], in travel order, by route key
 * @param notEnforcedPairs the not-enforced pairs (`routeA` < `routeB`)
 * @param crossingPairs the crossing section pairs
 */
internal class ConflictOverlapCounter(
	routeSections: Map<String, List<String>>,
	notEnforcedPairs: List<Pair<String, String>>,
	crossingPairs: List<SectionCrossing>
) : ConflictOverlapSource {
	private val sectionsOfRoute: Map<String, List<String>> =
		notEnforcedPairs
			.flatMap { listOf(it.first, it.second) }
			.distinct()
			.associateWith { routeSections[it].orEmpty() }
			.filterValues { it.isNotEmpty() }

	private val routesOfSection: Map<String, List<String>> =
		sectionsOfRoute.entries
			.flatMap { (route, sections) -> sections.distinct().map { it to route } }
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
				holder[section]?.takeIf { it.first == trainId }?.second ?: return false
			}
		return sequences.first() <= sequences.last()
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
