/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

/**
 * The key of one Parameter Sweep row of `report.md` (Issue #1333): the run parameters, the example and the recorded
 * model profile the run ran on. Within one arm's [ArmReport], runs with an equal key form one cell.
 *
 * Before #1333 the key was [RunParameters] alone, which has no example field, so two networks run with equal
 * parameters (`shuntingLoop` and `cervenyUjezd` on the rule-based arm, say) pooled into one row of the Decision
 * Hygiene and Railway Outcomes tables. Arm Comparison ([RunReportAggregator.aggregateByArm]) still pools every
 * example of an arm; only the sweep cells are split.
 *
 * Since Issue #1587 a `null` [DispatcherRunSnapshot.modelProfile] keeps that pooling: only the measured record was
 * written before the declared profile, and its runs' identity is their parameters. A record names its profile through
 * `profileId` and `profileOverrides` — nothing else of it is part of the key, the settings themselves stay
 * [RunParameters] or the record: two runs of one profile id that differ only in their `-D` overrides are different
 * runs anyway, and so are two runs whose parameters differ.
 *
 * @property profileId The profile id the run was declared with ([ModelProfileRecord.profileId]); `null` for a run
 *   without a recorded model profile, a file before schema 15 and a record written before schema 26.
 * @property profileOverrides The profile keys a `-D` flag changed for the run, sorted
 *   ([ModelProfileRecord.profileOverrides]); part of the key, so an overridden profile run is its own cell.
 *
 * @property example [DispatcherRunSnapshot.example]; `null` for a run that named none (a GUI run, a
 *   file before schema version 13), rendered as [UNNAMED]. Only [of] normalizes a blank name to
 *   `null`; the constructor itself trusts the caller.
 *
 * @property toolNames [DispatcherRunSnapshot.toolNames] (Issue #1588): part of the key since Issue #1636, so runs
 *   with different tool surfaces never pool; `null` for a run without an LLM tool surface.
 * @property trafficSeed The run's traffic seed where the run JSON records one (Issue #1636): the top-level
 *   `trafficSeed` key of #1641 (the replay header's `seed`), which a rule-based run records too, else the replay
 *   header of an LLM example's command stream (`ReplayHeaderRecord.seed`) of a file before that key; `null`
 *   otherwise. Part of the key, so runs of different traffic seeds never pool, and shown after the example.
 * @property toolMode The run's recorded tool mode (`modelProfile.toolMode`), `null` for the inlined default; part of the key,
 *   so a grid's tool-mode axis (Issue #1631) gives a row per mode, and named in the Profile cell when it is not the default.
 * @property pooledSeedSets For a pooled line of a grid that pools over seeds (Issue #1636): the number of distinct
 *   (sampling seed, traffic seed) pairs it pools; `null` for every ordinary row.
 *
 * @since Issue #1333 (Goal 6)
 */
internal data class ParameterSweepCellKey(
	val params: RunParameters,
	val example: String?,
	val profileId: String? = null,
	val profileOverrides: List<String> = emptyList(),
	val toolNames: List<String>? = null,
	val trafficSeed: Long? = null,
	val pooledSeedSets: Int? = null,
	val toolMode: String? = null
) {
	/** The Example cell of the row, with the traffic seed when the run recorded one (Issue #1636). */
	val exampleLabel: String
		get() = (example ?: UNNAMED) + (trafficSeed?.let { " (traffic seed $it)" } ?: "")

	/** The Seed cell of the row: the sampling seed, or the pooled mark of a pooled line (Issue #1636). */
	val seedLabel: String
		get() = pooledSeedSets?.let { "pooled over $it seed sets" } ?: params.seed?.toString() ?: "unset"

	/** This key without its seeds: the key of the pooled line it belongs to (Issue #1636). */
	val withoutSeeds: ParameterSweepCellKey
		get() = copy(params = params.copy(seed = null), trafficSeed = null)

	/** The Profile cell of the row: [UNRECORDED] when the run recorded no model profile (Issue #1587). */
	val profileLabel: String
		get() =
			profileId?.let { id ->
				val overridden = if (profileOverrides.isEmpty()) id else "$id [${profileOverrides.joinToString { "+$it" }}]"
				// Issue #1631: the tool mode is a run axis, named only off the inlined default, so older rows read as before.
				if (toolMode == null || toolMode == INLINED_TOOL_MODE) overridden else "$overridden ($toolMode)"
			} ?: UNRECORDED

	companion object {
		/** The Example cell of a run that named no example (a GUI run, a file before schema version 13). */
		const val UNNAMED = "(unnamed)"

		/** The Profile cell of a run with no recorded model profile (a rule-based run, a file before schema 15). */
		const val UNRECORDED = "-"

		/** The tool mode a Profile cell does not name (the default of every shipped profile). */
		private const val INLINED_TOOL_MODE = "INLINED_TOOL_CALLS"

		/**
		 * The traffic seed [snapshot] ran with: the run-JSON key of #1641, or - for a file before schema 37 - the
		 * replay header's seed (a dispatcher run recorded it there before the key existed; a rule-based arm records
		 * neither).
		 */
		fun recordedTrafficSeed(snapshot: DispatcherRunSnapshot): Long? =
			snapshot.trafficSeed ?: snapshot.commandStream?.header?.seed

		/** The key of the cell [snapshot] belongs to; a blank example counts as none, so it reads as [UNNAMED]. */
		fun of(snapshot: DispatcherRunSnapshot): ParameterSweepCellKey =
			ParameterSweepCellKey(
				snapshot.params,
				snapshot.example?.takeIf { it.isNotBlank() },
				snapshot.modelProfile?.profileId,
				snapshot.modelProfile?.profileOverrides.orEmpty(),
				snapshot.toolNames,
				recordedTrafficSeed(snapshot),
				// The inlined default and an unrecorded mode are one mode, as the Profile cell shows them (an aborted run records it).
				toolMode = snapshot.modelProfile?.toolMode?.takeUnless { it == INLINED_TOOL_MODE }
			)
	}
}

/**
 * One ranked Parameter Sweep row: its [key], the [report] aggregated over the cell's runs alone (its
 * `runCount`, `passingRuns` and gate are the cell's own), and the cell's summed [outcome].
 *
 * @since Issue #1333 (Goal 6)
 */
internal data class ParameterSweepCell(
	val key: ParameterSweepCellKey,
	val report: ArmReport,
	val outcome: RailwayOutcome
)

/**
 * The pooled lines of a grid that pools over seeds (Issue #1636; qa-engineer, decided): for each group of [cells] that
 * differ only in their seeds and hold more than one seed set, one line aggregated over all the group's runs by
 * [aggregate] and [outcomeOf], its key marked by [ParameterSweepCellKey.pooledSeedSets]. A group with one seed set
 * gets none: there is nothing to pool.
 */
internal fun pooledSeedCells(
	cells: List<ParameterSweepCell>,
	aggregate: (List<DispatcherRunSnapshot>) -> ArmReport,
	outcomeOf: (List<DispatcherRunSnapshot>) -> RailwayOutcome
): List<ParameterSweepCell> =
	cells
		.filter { it.report.snapshots.isNotEmpty() }
		.groupBy { it.report.arm to it.key.withoutSeeds }
		.filterValues { it.size > 1 }
		.map { (group, members) ->
			val runs = members.flatMap { it.report.snapshots }
			ParameterSweepCell(group.second.copy(pooledSeedSets = members.size), aggregate(runs), outcomeOf(runs))
		}

/**
 * The ranked [cells] of a grid that pools over seeds, with their pooled lines (Issue #1636): the cells of one group
 * (equal but for their seeds, as [pooledSeedCells] groups them) stay together, in the order of each group's best-ranked
 * cell, and each group's pooled line follows its own per-seed rows.
 */
internal fun withPooledSeedLines(
	cells: List<ParameterSweepCell>,
	aggregate: (List<DispatcherRunSnapshot>) -> ArmReport,
	outcomeOf: (List<DispatcherRunSnapshot>) -> RailwayOutcome
): List<ParameterSweepCell> {
	val pooledByGroup =
		pooledSeedCells(cells, aggregate, outcomeOf).associateBy { it.report.arm to it.key.copy(pooledSeedSets = null) }
	return cells
		.groupBy { it.report.arm to it.key.withoutSeeds }
		.flatMap { (group, members) -> members + listOfNotNull(pooledByGroup[group]) }
}
