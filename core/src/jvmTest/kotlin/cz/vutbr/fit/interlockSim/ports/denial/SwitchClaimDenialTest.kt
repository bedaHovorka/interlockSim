/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.9 (#1464): switch claims in ALL_PATHS_BLOCKED (1B-SP12.4).
 */
package cz.vutbr.fit.interlockSim.ports.denial

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch.Conf
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import org.junit.jupiter.api.Test

/**
 * A switch claimed by another train reaches the port denial as a [ConflictKind.SWITCH] blocker with its
 * holder and the position it is held in (#1463 Q4). The required position is known only when the
 * committer met the claim on that switch (`SwitchConfigOutcome.Locked`); a claim the scan merely finds
 * next to blocked track has none. The code stays `ALL_PATHS_BLOCKED` (WAIT), `blockedBy` lists the
 * blocking trains and `conflictAt` is the first blocker of the lowest-index candidate.
 *
 * vyhybna `zA -> doB1` has one candidate and needs `vA` in `MAIN`.
 */
class SwitchClaimDenialTest : DenialThroughPortTestBase() {
	private companion object {
		const val OTHER = "T2"
	}

	private fun contentionOf(result: RouteRequestResult): Denial.Contention {
		assertThat(result).isInstanceOf(RouteRequestResult.AllPathsBlocked::class)
		val denial = denialOf(result)
		assertThat(denial.code).isEqualTo(DenialCode.ALL_PATHS_BLOCKED)
		assertThat(denial.denialClass).isEqualTo(DenialClass.WAIT)
		return denial as Denial.Contention
	}

	@Test
	fun heldOnlyWhenScanFindsForeignClaim() {
		// T2 holds the whole route, blocks and vA: T1's candidate is refused on its blocks (Step 2b), and
		// the scan finds T2's claim on vA beside them, with no required position.
		assertThat(port().requestRoute(OTHER, "zA", "doB1")).isInstanceOf(RouteRequestResult.Reserved::class)

		val denial = contentionOf(port().requestRoute("T1", "zA", "doB1"))

		assertThat(denial.blockedBy).isEqualTo(listOf(OTHER))
		assertThat(denial.conflictAt?.kind, name = "conflictAt: the first blocker, a block").isEqualTo(ConflictKind.BLOCK)
		assertThat(denial.conflictAt?.holder).isEqualTo(OTHER)
		val candidate = denial.candidates.single()
		assertThat(candidate.candidateIndex).isEqualTo(0)
		assertThat(candidate.blockers)
			.contains(ConflictElement(ConflictKind.SWITCH, "vA", holder = OTHER, held = Conf.MAIN, required = null))
	}

	@Test
	fun requiredSetFromCommitterLocked() {
		// A live (flank) claim of T2 holds vA in BRANCH; T1's blocks are free, so the committer meets the
		// claim and knows the position T1 needs.
		val vA = findSwitchByName("vA")
		vA.changeConf()
		registry.registerFlankSwitches(OTHER, listOf(vA))

		val denial = contentionOf(port().requestRoute("T1", "zA", "doB1"))

		val claim = ConflictElement(ConflictKind.SWITCH, "vA", holder = OTHER, held = Conf.BRANCH, required = Conf.MAIN)
		assertThat(denial.conflictAt).isEqualTo(claim)
		assertThat(denial.blockedBy).isEqualTo(listOf(OTHER))
		assertThat(denial.candidates.single().blockers).isEqualTo(listOf(claim))
	}

	@Test
	fun claimAlreadyInRequiredPositionShowsAsClaimOnly() {
		// T2's claim holds vA in MAIN, the position T1 needs: the conflict is the claim, not the position.
		registry.registerFlankSwitches(OTHER, listOf(findSwitchByName("vA")))

		val denial = contentionOf(port().requestRoute("T1", "zA", "doB1"))

		assertThat(denial.conflictAt)
			.isEqualTo(ConflictElement(ConflictKind.SWITCH, "vA", holder = OTHER, held = Conf.MAIN, required = Conf.MAIN))
	}
}
