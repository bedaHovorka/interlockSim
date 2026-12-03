/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.navigation

import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * Who blocks whom (Issue #1269, Goal 9B demand 1): the block-owner query behind
 * [PathReservationService.getBlockOwner] and the per-candidate "blocked by" record of a refused
 * [PathReservationService.reservePath].
 *
 * A pure query over the [registry] and the blocks' own state: it changes nothing.
 * **NOT thread-safe**, like its owner: single-threaded simulation access only.
 */
internal class CandidateBlockerScan(
	private val registry: PathReservationRegistry
) {
	/**
	 * The train that keeps [block] from other trains: its registry owner; else the train the block
	 * records as reserved for ([DynamicTrackBlock.trainName]) or standing on it -- a block held
	 * without a registry entry, the Issue #893 shape; `null` when no train is attributed.
	 */
	fun ownerOf(block: DynamicTrackBlock): String? = registry.getOwner(block) ?: block.trainName ?: block.occupant?.name

	/**
	 * What keeps [trainId] out of candidate number [candidateIndex], whose blocks are [blocks]:
	 * every block another train holds or that is not FREE, and every switch at the ends of ANY
	 * block of the candidate (not only the blocked ones) whose live claim belongs to another train.
	 * A stale claim is left out: [trainId]'s next attempt reclaims it before its switch check
	 * (`CandidateCommitter` Step 2e.5), so it never refuses.
	 *
	 * Called after the candidate's own rollback, so nothing of [trainId]'s attempt is in the result.
	 *
	 * Each claim also records the switch's position at the scan and, when the committer met the claim
	 * on that very switch ([locked], Issue #1464), the position the candidate needs. The committer's
	 * entry joins the scan's switch by the dynamic switch equality (`DynamicRailSwitch.equals`,
	 * stable identity on the shared `staticRef`), not by wrapper reference identity: a duplicated
	 * dynamic wrapper instance of the same switch still joins, where a reference-identity match would
	 * degrade its `required` to null. The same equality keys this function's own claim maps below.
	 * A [locked] switch the scan does not list as a claim adds nothing: the scan alone decides the
	 * blockers.
	 */
	fun scan(
		trainId: String,
		candidateIndex: Int,
		blocks: List<DynamicTrackBlock>,
		locked: SwitchConfigOutcome.Locked? = null
	): PathReservationService.BlockedCandidate {
		val blockedBlocks = linkedMapOf<DynamicTrackBlock, String?>()
		for (block in blocks) {
			val owner = ownerOf(block)
			if (owner != trainId && (owner != null || block.getState() != TrackFacility.State.FREE)) {
				blockedBlocks[block] = owner
			}
		}
		val lockedSwitches = linkedMapOf<DynamicRailSwitch, String>()
		val positions = linkedMapOf<DynamicRailSwitch, PathReservationService.ClaimedSwitchPosition>()
		for (switch in blocks.flatMap { it.ends().filterIsInstance<DynamicRailSwitch>() }.distinct()) {
			val owner = registry.getSwitchOwner(switch)
			if (owner != null && owner != trainId && !registry.isStaleSwitchOwnership(switch)) {
				lockedSwitches[switch] = owner
				positions[switch] =
					PathReservationService.ClaimedSwitchPosition(
						held = switch.conf,
						required = locked?.takeIf { it.switch == switch }?.required
					)
			}
		}
		if (locked != null && locked.switch !in lockedSwitches) {
			logger.debug {
				"reservePath: candidate $candidateIndex met a claim on ${locked.switch.staticRef.getName()} " +
					"that the blocker scan does not list; it adds no blocker"
			}
		}
		return PathReservationService.BlockedCandidate(candidateIndex, blockedBlocks, lockedSwitches, positions)
	}
}
