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

/**
 * The conflict types of spec #1487 Section 1, with their letter. (a)-(d) are derived; (e) flank
 * and (f) overlap are never derived and appear only as table-level [ModelStatus.NOT_MODELLED].
 */
enum class ConflictType(
	val code: Char
) {
	/** (a) The two routes have a track section in common. */
	SHARED_SECTION('a'),

	/** (b) The two routes need one switch in different positions. */
	SWITCH_POSITION('b'),

	/** (c) The two routes cross on a diamond; derived from the grid geometry, never enforced. */
	CROSSING('c'),

	/** (d) The two routes run over a shared section in opposite directions; refines (a). */
	OPPOSING('d'),

	/** (e) Flank protection (*odvratná výhybka*): not modelled (limitation B2). */
	FLANK('e'),

	/** (f) Overlap behind the end signal: not modelled (limitation B3). */
	OVERLAP('f')
}

/** The table-level status of a conflict type the model cannot express. */
enum class ModelStatus {
	NOT_MODELLED
}

/**
 * Two track sections whose grid segments properly cross (rule (c) of spec #1487), named by their
 * `sectionId` ([BlockOccupancyReading.sectionId]), with [firstSectionId] < [secondSectionId] by `String.compareTo`.
 */
data class SectionCrossing(
	val firstSectionId: String,
	val secondSectionId: String
)

/**
 * The sections that touch a route at its two ends (Issue #1616), named by their `sectionId`, in `String` order: what
 * lies behind the route's first section at its entry end and ahead of its last section at its exit end. An empty
 * [beforeEntrySectionIds] means the route enters at the edge of the network (an InOut). The R40 count reads the
 * travel direction of a route of one section from them.
 */
data class RouteEnds(
	val beforeEntrySectionIds: List<String>,
	val afterExitSectionIds: List<String>
)

/**
 * One unordered conflicting pair of train routes (spec #1487 Section 4), with [routeA] < [routeB] by
 * `String.compareTo`. Both are route keys `from→to[sw1:POS,…]`, byte-identical to
 * [RouteTableEntry.routeKey], so a reader can join the pair with the [RouteTable].
 *
 * @property types the non-empty subset of {a, b, c, d} that applies
 * @property sharedSectionIds the `sectionId`s of the track sections behind (a)/(d), sorted
 * @property switches the switches behind (b) as `name:POS_A/POS_B` (routeA's position first), sorted
 * @property crossings the crossing section pairs behind (c), sorted
 * @property enforced `true` iff [types] contains (a), (b) or (d): the reservation path refuses the pair.
 *   `false` marks a (c)-only pair the reservation path grants although the routes cross (owner ruling R40)
 * @property lineTrack `true` iff the pair shares at least one section and every shared section is an
 *   InOut line section; `false` for a (c)-only pair
 */
data class ConflictingRoutePair(
	val routeA: String,
	val routeB: String,
	val types: Set<ConflictType>,
	val sharedSectionIds: List<String>,
	val switches: List<String>,
	val crossings: List<SectionCrossing>,
	val enforced: Boolean,
	val lineTrack: Boolean
) {
	/**
	 * The pair key `routeA|routeB`. Its `|` separator inherits the table's own constraint
	 * (`ConflictingRoutesTable`): a route key may not contain `|`, and the same keys joined by it are the same pair.
	 */
	val pairKey: String get() = "$routeA|$routeB"
}

/**
 * The conflicting-routes table, *nepřátelské jízdní cesty* (Issue #1535, spec #1487), as an immutable value
 * view (Issue #1592): every pair of train routes that the interlocking may not have set at the same time,
 * derived only from the static network.
 *
 * Built only by the public entry `context.navigation.buildConflictingRoutesView`, at wiring, before `run()`;
 * passed on as a value. It is information for the dispatcher and for tests (owner ruling R6): no code on the
 * reservation path reads it, and an absent pair means "not in conflict as far as the model can tell", never
 * "safe to set now".
 *
 * @property rows every conflicting pair, in pair-key order
 * @property notModelled the table-level marks of the types the model cannot express: flank (e) and overlap (f)
 * @property routeSectionIds the `sectionId`s of every route named in [rows], in travel order, by route key (Issue
 *   #1616: the R40 count tells when such a route is live)
 * @property routeEnds the sections touching every route named in [rows] at its entry and exit end, by route key
 *   (Issue #1616: the travel direction of a route of one section)
 */
@ConsistentCopyVisibility
data class ConflictingRoutesView internal constructor(
	val rows: List<ConflictingRoutePair>,
	val notModelled: Map<ConflictType, ModelStatus>,
	val routeSectionIds: Map<String, List<String>>,
	val routeEnds: Map<String, RouteEnds>
) {
	private val rowByPairKey: Map<String, ConflictingRoutePair> by lazy { rows.associateBy { it.pairKey } }

	/** The (c)-only pairs the reservation path does not refuse (`enforced = false`, owner ruling R40). */
	val notEnforcedRows: List<ConflictingRoutePair> get() = rows.filter { !it.enforced }

	/** The row of the pair ([keyA], [keyB]) in either order, or `null` when the two do not conflict. */
	fun conflictBetween(
		keyA: String,
		keyB: String
	): ConflictingRoutePair? = if (keyA < keyB) rowByPairKey["$keyA|$keyB"] else rowByPairKey["$keyB|$keyA"]
}
