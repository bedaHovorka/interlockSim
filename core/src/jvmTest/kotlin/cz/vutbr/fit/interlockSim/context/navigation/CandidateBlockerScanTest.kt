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

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotSameInstanceAs
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch.Conf
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Pins [CandidateBlockerScan] directly (PR #1552 review, RM2): the per-candidate blocker query behind
 * the `ALL_PATHS_BLOCKED` denial. The through-the-port pins of the same join live in
 * `SwitchClaimDenialTest`; this class pins the scan's own unit seam, where a fixture can build what the
 * port cannot: two genuine wrapper instances of one switch (`toDynamic` caches one wrapper per cell, so
 * a request through the port always meets itself).
 */
@DisplayName("Candidate blocker scan")
class CandidateBlockerScanTest : PathReservationServiceTestBase() {
	/**
	 * The committer's [SwitchConfigOutcome.Locked] entry joins the scan's switch by the dynamic
	 * switch equality (`DynamicRailSwitch.equals`, stable identity on the shared `staticRef`), not by
	 * wrapper reference identity: a duplicated dynamic wrapper instance of the same switch still
	 * joins, so the denial carries the position the candidate needs instead of degrading `required`
	 * to null.
	 *
	 * `held` comes from the scan side (the grid wrapper's live configuration) and `required` from the
	 * committer side (the duplicated wrapper's [SwitchConfigOutcome.Locked] record), so the two halves
	 * below are read off two different instances joined by the shared `staticRef` of `vA`.
	 */
	@Test
	fun `a duplicated wrapper instance of the claimed switch still joins the required position`() {
		val vA = findSwitchByName("vA")
		registry.registerFlankSwitches(OTHER, listOf(vA))
		val duplicate = DynamicRailSwitch(vA.staticRef)
		assertThat(duplicate, name = "the fixture really builds two instances").isNotSameInstanceAs(vA)
		val locked = SwitchConfigOutcome.Locked(duplicate, OTHER, held = Conf.BRANCH, required = Conf.MAIN)

		val blocked = CandidateBlockerScan(registry).scan("T1", 0, listOf(blockBetween("zA", "vA")), locked)

		val claim = blocked.lockedSwitches.entries.single()
		assertThat(claim.key, name = "the claim is recorded under the scan's own wrapper").isSameInstanceAs(vA)
		assertThat(claim.value, name = "the claim holder").isEqualTo(OTHER)
		val position = blocked.lockedSwitchPositions.getValue(vA)
		// held == MAIN relies on the base fixture leaving vA's live conf at its untouched MAIN default
		// (`conf` is per-wrapper-instance state, not derived from the static ref), so a future fixture
		// that reconfigures vA silently flips this assertion.
		assertThat(position.held, name = "held, off the scan-side wrapper").isEqualTo(Conf.MAIN)
		assertThat(position.required, name = "required, joined off the committer's entry").isEqualTo(Conf.MAIN)
	}

	/**
	 * Without a committer entry for the switch the position has no `required` -- the scan-side-only
	 * claim stays as the through-the-port pin `SwitchClaimDenialTest.heldOnlyWhenScanFindsForeignClaim`
	 * has it.
	 */
	@Test
	fun `a claim the committer never met keeps a null required position`() {
		val vA = findSwitchByName("vA")
		registry.registerFlankSwitches(OTHER, listOf(vA))

		val blocked = CandidateBlockerScan(registry).scan("T1", 0, listOf(blockBetween("zA", "vA")))

		assertThat(blocked.lockedSwitches, name = "the scan still lists the foreign claim").isNotEmpty()
		assertThat(blocked.lockedSwitchPositions[vA]?.required).isNull()
	}

	private companion object {
		const val OTHER = "T2"
	}
}
