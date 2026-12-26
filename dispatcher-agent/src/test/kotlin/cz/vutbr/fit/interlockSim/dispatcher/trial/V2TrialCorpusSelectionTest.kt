/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.trial

import assertk.assertThat
import assertk.assertions.each
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * The corpus selection (Issue #1630; traffic-simulation-expert ruling 2026-12-19): every tool draws its 20 target
 * messages from cycles where a call of it is legal, except `reroute`, which draws them from cycles where a train holds
 * an unentered route, legal reroute or not.
 */
@DisplayName("The V2 corpus draws reroute from unentered-route cycles, every other tool from legal ones (Issue #1630)")
class V2TrialCorpusSelectionTest {
	private val others = V2TrialCorpus.TOOLS.toSet() - "reroute"

	/** Ticks 1..80: every tool but reroute legal; an unentered route at the even ticks; reroute legal at the odd ones. */
	private val cycles =
		(1L..CYCLES).map { tick ->
			val even = tick % 2 == 0L
			V2TrialCorpus.Cycle(
				tick,
				tick.toDouble(),
				"cycle $tick",
				if (even) others else others + "reroute",
				holdsUnenteredRoute = even
			)
		}

	@Test
	fun `the reroute selection takes only cycles with an unentered route`() {
		val reroute = V2TrialCorpus.select(cycles).filter { it.targetTool == "reroute" }

		assertThat(reroute).hasSize(V2TrialCorpus.PER_TOOL)
		assertThat(reroute.map { it.step % 2 }).each { it.isEqualTo(0L) }
	}

	@Test
	fun `every other tool is drawn from the cycles where it is legal`() {
		val set = V2TrialCorpus.select(cycles).filter { it.targetTool == "set_route" }

		assertThat(set).hasSize(V2TrialCorpus.PER_TOOL)
		assertThat(V2TrialCorpus.Cycle(1L, 1.0, "m", emptySet(), holdsUnenteredRoute = true).selects("set_route"))
			.isEqualTo(false)
	}

	private companion object {
		const val CYCLES = 80L
	}
}
