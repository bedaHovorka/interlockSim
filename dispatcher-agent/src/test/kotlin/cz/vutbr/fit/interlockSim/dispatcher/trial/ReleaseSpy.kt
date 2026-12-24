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
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext

/**
 * The `track` hook of a trial run that only watches (Issue #1807): at each new context it counts the earlier ones
 * still open. It does not close anything, so a context is closed only when its creator closes it, and it drops the
 * closed ones, so it keeps no finished run reachable.
 */
class ReleaseSpy : (DefaultSimulationContext) -> DefaultSimulationContext {
	private val open = mutableListOf<DefaultSimulationContext>()
	private var opened = 0
	private var foundOpen = 0

	override fun invoke(context: DefaultSimulationContext): DefaultSimulationContext {
		open.removeAll { it.scope.closed }
		foundOpen += open.size
		open += context
		opened++
		return context
	}

	/**
	 * [expected] contexts were made (any number above zero when `null`), each found every earlier one closed, and none
	 * is open now.
	 */
	fun assertReleased(expected: Int? = null) {
		if (expected == null) {
			assertThat(opened, name = "contexts opened").isGreaterThan(0)
		} else {
			assertThat(opened, name = "contexts opened").isEqualTo(expected)
		}
		assertThat(foundOpen, name = "earlier contexts still open when a new one was made").isEqualTo(0)
		assertThat(open.count { !it.scope.closed }, name = "contexts left open").isEqualTo(0)
	}
}
