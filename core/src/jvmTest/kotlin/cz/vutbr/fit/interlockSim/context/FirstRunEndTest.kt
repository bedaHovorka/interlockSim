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

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.exceptions.EngineStalledException
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * The one end cause of a run (Issue #1586, closing #1549): the first writer wins, later writers are ignored. Holder
 * level, no thread: both orders of the user stop and the simulation thread's cause.
 */
@DisplayName("FirstRunEnd: one end cause per run, first writer wins (Issue #1586)")
class FirstRunEndTest {
	@Test
	@DisplayName("is empty until a writer records the run's end")
	fun emptyUntilWritten() {
		val end = FirstRunEnd()
		assertThat(end.value).isNull()
		assertThat(end.isWritten).isFalse()
	}

	@Test
	@DisplayName("the user stop first: a failure written after it is ignored and the run is a user stop")
	fun userStopFirstWins() {
		val end = FirstRunEnd()
		assertThat(end.record(HostRunEnd.USER_STOP)).isTrue()
		assertThat(end.record(HostRunEnd.ended(SimulationException("surfaced by the interrupt")))).isFalse()

		assertThat(end.value).isSameInstanceAs(HostRunEnd.USER_STOP)
		assertThat(end.value?.stoppedByUser).isEqualTo(true)
		assertThat(end.value?.failure).isNull()
	}

	@Test
	@DisplayName("the failure first: a user stop after it is ignored and the run keeps its failure")
	fun failureFirstWins() {
		val failure = SimulationException("the process failed")
		val end = FirstRunEnd()
		assertThat(end.record(HostRunEnd.ended(failure))).isTrue()
		assertThat(end.record(HostRunEnd.USER_STOP)).isFalse()

		assertThat(end.value?.stoppedByUser).isEqualTo(false)
		assertThat(end.value?.failure).isSameInstanceAs(failure)
	}

	@Test
	@DisplayName("a run that ended on its own without a failure is neither a user stop nor a failure")
	fun endedOnItsOwn() {
		val end = FirstRunEnd()
		end.record(HostRunEnd.ended(null))
		assertThat(end.value?.stoppedByUser).isEqualTo(false)
		assertThat(end.value?.failure).isNull()
		assertThat(end.value?.abandonedAt).isNull()
	}

	@Test
	@DisplayName("an abandoned run replaces the simulation thread's own cause, never a user stop")
	fun abandonReplacesTheRunsCauseButNotAUserStop() {
		val stalled = EngineStalledException(42.0)
		val ranOut = FirstRunEnd()
		ranOut.record(HostRunEnd.ended(SimulationException("before the spin")))
		assertThat(ranOut.recordAbandon(stalled, 42.0)).isTrue()
		assertThat(ranOut.value?.failure).isSameInstanceAs(stalled)
		assertThat(ranOut.value?.abandonedAt).isEqualTo(42.0)

		val stopped = FirstRunEnd()
		stopped.record(HostRunEnd.USER_STOP)
		assertThat(stopped.recordAbandon(stalled, 42.0)).isFalse()
		assertThat(stopped.value).isSameInstanceAs(HostRunEnd.USER_STOP)
	}
}
