/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotSameInstanceAs
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import kotlin.test.Test

/** The end cause of each run of one context (Issue #1586): prepared or fresh, never reused by a second run. */
class RunEndSlotTest {
	@Test
	fun `a run records into the prepared value and a second run starts on a fresh one`() {
		val slot = RunEndSlot()
		val prepared = slot.prepare()
		prepared.record(HostRunEnd.USER_STOP)

		slot.recordRun { }

		assertThat(slot.current).isSameInstanceAs(prepared)
		assertThat(slot.current.value).isSameInstanceAs(HostRunEnd.USER_STOP)

		slot.recordRun { }

		assertThat(slot.current).isNotSameInstanceAs(prepared)
		assertThat(slot.current.value?.stoppedByUser).isEqualTo(false)
		assertThat(slot.current.value?.failure).isNull()
	}

	@Test
	fun `a run that throws records its run failure and rethrows it`() {
		val slot = RunEndSlot()
		val failure = ProcessFailedException(IllegalStateException("the run failed"), "T1")

		assertFailure { slot.recordRun { throw failure } }.transform { it }.isSameInstanceAs(failure)

		assertThat(slot.current.value?.failure).isSameInstanceAs(failure)
	}
}
