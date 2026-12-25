/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import org.junit.jupiter.api.Test

/**
 * The rule of Issue #1833, fed by hand: after a cycle that handed a batch over, the next cycle starts only on an
 * observation O later than the drain D that carried the batch out.
 */
class SettledPictureGateTest {
	private var settled = 0L
	private var held = emptySet<Long>()
	private var published = 0L
	private val gate = SettledPictureGate({ settled }, { held }, { published })

	private fun drain(tick: Long) {
		gate.beforeDrain()
		gate.afterDrain(tick)
	}

	@Test
	fun `without a cycle before it every observation starts a cycle`() {
		assertThat(gate.admits(1L)).isTrue()
	}

	@Test
	fun `an observation before or at the drain is refused and the next one is taken`() {
		published = 10L
		gate.cycleEnded(1L, postedEmergency = false)
		settled = 1L
		drain(11L)

		assertThat(gate.admits(10L), name = "O = D - 1").isFalse()
		assertThat(gate.admits(11L), name = "O = D").isFalse()
		assertThat(gate.admits(12L), name = "O = D + 1").isTrue()
		assertThat(gate.refusedObservations, name = "refused observations").isEqualTo(2L)
		assertThat(gate.forcedOpenings, name = "forced openings").isEqualTo(0L)
	}

	@Test
	fun `a later empty drain does not move the drain of the batch`() {
		published = 10L
		gate.cycleEnded(1L, postedEmergency = false)
		settled = 1L
		drain(11L)
		drain(12L)

		assertThat(gate.admits(12L), name = "O = D + 1 after the drain of that step").isTrue()
	}

	@Test
	fun `a batch settled during a drain counts from the next drain`() {
		published = 10L
		gate.cycleEnded(1L, postedEmergency = false)
		gate.beforeDrain()
		settled = 1L
		gate.afterDrain(11L)

		assertThat(gate.admits(12L), name = "not drained yet").isFalse()
		drain(12L)
		assertThat(gate.admits(12L), name = "O = D").isFalse()
		assertThat(gate.admits(13L), name = "O = D + 1").isTrue()
	}

	@Test
	fun `a cycle with a held row waits until the row has left`() {
		published = 10L
		gate.cycleEnded(1L, postedEmergency = false)
		settled = 1L
		held = setOf(1L)
		drain(11L)
		assertThat(gate.admits(12L), name = "row held").isFalse()

		held = emptySet()
		drain(12L)
		assertThat(gate.admits(12L), name = "O = D of the row").isFalse()
		assertThat(gate.admits(13L), name = "O = D + 1 of the row").isTrue()
	}

	@Test
	fun `a cycle that posted only an emergency waits for the second observation after it`() {
		published = 10L
		gate.cycleEnded(null, postedEmergency = true)

		assertThat(gate.admits(11L), name = "O = L + 1").isFalse()
		assertThat(gate.admits(12L), name = "O = L + 2").isTrue()
	}

	@Test
	fun `a cycle that did nothing holds nothing back`() {
		published = 10L
		gate.cycleEnded(null, postedEmergency = false)

		assertThat(gate.admits(10L)).isTrue()
	}

	@Test
	fun `a batch that never settles opens the gate after the bound and is counted`() {
		published = 10L
		gate.cycleEnded(1L, postedEmergency = false)

		val bound = SettledPictureGate.BOUND_STEPS
		assertThat(gate.admits(10L + bound - 1), name = "before the bound").isFalse()
		assertThat(gate.admits(10L + bound), name = "at the bound").isTrue()
		assertThat(gate.forcedOpenings, name = "forced openings").isEqualTo(1L)
	}

	@Test
	fun `a preview of an observation counts nothing`() {
		published = 10L
		gate.cycleEnded(1L, postedEmergency = false)

		assertThat(gate.permits(11L)).isFalse()
		assertThat(gate.permits(10L + SettledPictureGate.BOUND_STEPS)).isTrue()
		assertThat(gate.refusedObservations, name = "refused observations").isEqualTo(0L)
		assertThat(gate.forcedOpenings, name = "forced openings").isEqualTo(0L)
	}
}
