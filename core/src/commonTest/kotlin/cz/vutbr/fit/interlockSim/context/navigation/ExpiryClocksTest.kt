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
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import kotlin.test.Test

/**
 * [ExpiryClocks], the per-context seam of the three expiry clocks (Issue #1484 row (a), ruling C1): a frozen train's
 * clocks stand still, and its floor is the simulated time of its latest thaw or restart. The floor is per train
 * (per owner) and only moves forward.
 */
class ExpiryClocksTest {
	private val clocks = ExpiryClocks()

	@Test
	fun `an untouched train is not frozen and has no floor`() {
		assertThat(clocks.isFrozen("T1")).isFalse()
		assertThat(clocks.floor("T1")).isNull()
	}

	@Test
	fun `a freeze stands until the thaw and the thaw sets the floor to the thaw time`() {
		clocks.freeze("T1")
		assertThat(clocks.isFrozen("T1")).isTrue()
		assertThat(clocks.floor("T1"), name = "no floor while frozen and never thawed").isNull()

		clocks.thaw("T1", 140.0)

		assertThat(clocks.isFrozen("T1")).isFalse()
		assertThat(clocks.floor("T1")).isEqualTo(140.0)
	}

	@Test
	fun `the floor only moves forward`() {
		clocks.restart("T1", 200.0)
		clocks.restart("T1", 150.0)

		assertThat(clocks.floor("T1")).isEqualTo(200.0)
	}

	@Test
	fun `two trains' interleaved holds and thaws keep separate clocks`() {
		clocks.freeze("T1")
		clocks.freeze("T2")
		clocks.thaw("T1", 100.0)

		assertThat(clocks.isFrozen("T1"), name = "T1 after its own thaw").isFalse()
		assertThat(clocks.isFrozen("T2"), name = "T2 after T1's thaw").isTrue()
		assertThat(clocks.floor("T2"), name = "T2's floor after T1's thaw").isNull()

		clocks.freeze("T1")
		clocks.thaw("T2", 120.0)
		clocks.thaw("T1", 130.0)

		assertThat(clocks.floor("T1")).isEqualTo(130.0)
		assertThat(clocks.floor("T2")).isEqualTo(120.0)
		assertThat(clocks.isFrozen("T1")).isFalse()
		assertThat(clocks.isFrozen("T2")).isFalse()
	}

	@Test
	fun `the empty reading answers not frozen and no floor`() {
		assertThat(ExpiryClockReading.NONE.isFrozen("T1")).isFalse()
		assertThat(ExpiryClockReading.NONE.floor("T1")).isNull()
	}
}
