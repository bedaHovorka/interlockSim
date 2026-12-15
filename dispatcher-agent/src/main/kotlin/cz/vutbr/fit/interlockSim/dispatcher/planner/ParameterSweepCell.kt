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
 * @since Issue #1333 (Goal 6)
 */
internal data class ParameterSweepCellKey(
	val params: RunParameters,
	val example: String?,
	val profileId: String? = null,
	val profileOverrides: List<String> = emptyList()
) {
	/** The Example cell of the row. */
	val exampleLabel: String get() = example ?: UNNAMED

	/** The Profile cell of the row: [UNRECORDED] when the run recorded no model profile (Issue #1587). */
	val profileLabel: String
		get() =
			profileId?.let { id -> if (profileOverrides.isEmpty()) id else "$id [${profileOverrides.joinToString { "+$it" }}]" }
				?: UNRECORDED

	companion object {
		/** The Example cell of a run that named no example (a GUI run, a file before schema version 13). */
		const val UNNAMED = "(unnamed)"

		/** The Profile cell of a run with no recorded model profile (a rule-based run, a file before schema 15). */
		const val UNRECORDED = "-"

		/** The key of the cell [snapshot] belongs to; a blank example counts as none, so it reads as [UNNAMED]. */
		fun of(snapshot: DispatcherRunSnapshot): ParameterSweepCellKey =
			ParameterSweepCellKey(
				snapshot.params,
				snapshot.example?.takeIf { it.isNotBlank() },
				snapshot.modelProfile?.profileId,
				snapshot.modelProfile?.profileOverrides.orEmpty()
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
