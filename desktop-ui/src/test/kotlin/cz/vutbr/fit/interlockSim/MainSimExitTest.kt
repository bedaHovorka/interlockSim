/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.io.File
import java.util.concurrent.TimeUnit

/** The process exit code of a failed `sim` run (Issue #1988). */
@DisplayName("sim mode exits with a non-zero code when its run failed (#1988)")
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MainSimExitTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@Test
	fun `a failed or stalled run exits with its exit code`() {
		val codes = mutableListOf<Int>()

		exitOnFailedRun(RunOutcome.TERMINATED_EARLY) { codes += it }
		exitOnFailedRun(RunOutcome.ENGINE_STALLED) { codes += it }

		assertThat(codes).containsExactly(
			RunOutcome.TERMINATED_EARLY.exitCode,
			RunOutcome.ENGINE_STALLED.exitCode
		)
	}

	@Test
	fun `exitOnFailedRun leaves a completed run and a run that never started alone`() {
		val codes = mutableListOf<Int>()

		exitOnFailedRun(RunOutcome.COMPLETED) { codes += it }
		exitOnFailedRun(RunOutcome.NOT_STARTED) { codes += it }

		assertThat(codes).isEmpty()
	}

	@Test
	fun `a layout that does not load is not started`() {
		val root = File("build/tmp/mainSimExitTest").apply { mkdirs() }
		val outcome = get<Main>().loadSim(arrayOf("sim", root.resolve("missing.xml").path))

		assertThat(outcome).isEqualTo(RunOutcome.NOT_STARTED)
	}
}
