/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.exceptions

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test

/**
 * The process name a [ProcessFailure] records (Issue #1112), the same on the JVM and on Kotlin/Native:
 * the process's own `toString()`, else its simple class name, else `unknown`; and the shared lookup
 * [runFailureOf] of the failure a run threw.
 */
class ProcessFailedExceptionTest {
	private class Named {
		override fun toString(): String = "T42"
	}

	private class Unnamed

	private class Throwing {
		override fun toString(): String = error("no name")
	}

	@Test
	fun `a process with its own toString is named by it`() {
		assertThat(ProcessFailedException.processNameOf(Named())).isEqualTo("T42")
	}

	@Test
	fun `a process with the identity toString is named by its simple class name`() {
		assertThat(ProcessFailedException.processNameOf(Unnamed())).isEqualTo("Unnamed")
	}

	@Test
	fun `an anonymous process with the identity toString is unknown`() {
		val anonymous = object {}

		assertThat(ProcessFailedException.processNameOf(anonymous)).isEqualTo("unknown")
	}

	@Test
	fun `runFailureOf finds a run failure itself or as suppressed and nothing else`() {
		val failure = ProcessFailedException(IllegalStateException("fault"), Named())
		val cancellation = CancellationException("run-end cancellation").apply { addSuppressed(failure) }

		assertThat(runFailureOf(failure)).isSameInstanceAs(failure)
		assertThat(runFailureOf(cancellation)).isSameInstanceAs(failure)
		assertThat(runFailureOf(IllegalStateException("other"))).isNull()
	}

	@Test
	fun `no process is unknown`() {
		assertThat(ProcessFailedException.processNameOf(null)).isEqualTo("unknown")
	}

	@Test
	fun `a process whose toString throws is named by its simple class name`() {
		assertThat(ProcessFailedException.processNameOf(Throwing())).isEqualTo("Throwing")
	}

	@Test
	fun `an anonymous process whose toString throws is unknown`() {
		val anonymous =
			object {
				override fun toString(): String = error("no name")
			}

		assertThat(ProcessFailedException.processNameOf(anonymous)).isEqualTo("unknown")
	}

	@Test
	fun `an anonymous exception class is recorded as unknown`() {
		val failure = ProcessFailedException(object : RuntimeException("fault") {}, Named())

		assertThat(failure.processFailure.exceptionType).isEqualTo("unknown")
		assertThat(failure.processFailure.message).isEqualTo("fault")
	}
}
