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
import kotlin.test.Test

/**
 * The one end cause of a run (Issue #1586, closing #1549): the first writer wins, later writers are ignored. Holder
 * level, no thread: both orders of the user stop and the simulation thread's cause.
 */
class FirstRunEndTest {
	/** is empty until a writer records the run's end */
	@Test
	fun emptyUntilWritten() {
		val end = FirstRunEnd()
		assertThat(end.value).isNull()
		assertThat(end.isWritten).isFalse()
	}

	/** the user stop first: a failure written after it is ignored and the run is a user stop */
	@Test
	fun userStopFirstWins() {
		val end = FirstRunEnd()
		assertThat(end.record(HostRunEnd.USER_STOP)).isTrue()
		assertThat(end.record(HostRunEnd.ended(SimulationException("surfaced by the interrupt")))).isFalse()

		assertThat(end.value).isSameInstanceAs(HostRunEnd.USER_STOP)
		assertThat(end.value?.stoppedByUser).isEqualTo(true)
		assertThat(end.value?.failure).isNull()
	}

	/** the failure first: a user stop after it is ignored and the run keeps its failure */
	@Test
	fun failureFirstWins() {
		val failure = SimulationException("the process failed")
		val end = FirstRunEnd()
		assertThat(end.record(HostRunEnd.ended(failure))).isTrue()
		assertThat(end.record(HostRunEnd.USER_STOP)).isFalse()

		assertThat(end.value?.stoppedByUser).isEqualTo(false)
		assertThat(end.value?.failure).isSameInstanceAs(failure)
	}

	/** a run that ended on its own without a failure is neither a user stop nor a failure */
	@Test
	fun endedOnItsOwn() {
		val end = FirstRunEnd()
		end.record(HostRunEnd.ended(null))
		assertThat(end.value?.stoppedByUser).isEqualTo(false)
		assertThat(end.value?.failure).isNull()
		assertThat(end.value?.abandonedAt).isNull()
	}

	/** an abandoned run replaces the simulation thread's own cause */
	@Test
	fun abandonReplacesTheRunsCause() {
		val stalled = EngineStalledException(42.0)
		val ranOut = FirstRunEnd()
		ranOut.record(HostRunEnd.ended(SimulationException("before the spin")))
		assertThat(ranOut.recordAbandon(stalled, 42.0)).isTrue()
		assertThat(ranOut.value?.failure).isSameInstanceAs(stalled)
		assertThat(ranOut.value?.abandonedAt).isEqualTo(42.0)
	}

	/**
	 * A user-stopped run whose thread spins is abandoned too: the user stop stays the cause (ruling #1586), and the
	 * abandon time is attached to it, so the host persists the engine-stall record of a kernel that still runs.
	 */
	@Test
	fun userStopThenAbandonKeepsTheUserStopAndCarriesTheAbandonTime() {
		val stopped = FirstRunEnd()
		stopped.record(HostRunEnd.USER_STOP)

		assertThat(stopped.recordAbandon(EngineStalledException(42.0), 42.0), name = "recorded").isTrue()
		assertThat(stopped.value?.stoppedByUser, name = "stopped by the user").isEqualTo(true)
		assertThat(stopped.value?.failure, name = "failure").isNull()
		assertThat(stopped.value?.abandonedAt, name = "abandon time").isEqualTo(42.0)
		assertThat(stopped.recordAbandon(EngineStalledException(43.0), 43.0), name = "a second abandon").isFalse()
		assertThat(stopped.value?.abandonedAt, name = "abandon time after a second abandon").isEqualTo(42.0)
	}
}
