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
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.testutil.SourceScan
import org.junit.jupiter.api.Test
import kotlin.reflect.KVisibility

/**
 * Visibility tripwire of Issue #1460: the destructive end-of-run flush of unresolved contention is not
 * reachable from the dispatcher.
 *
 * Its only owner is `DefaultSimulationContext.run` at the end of a run; a mid-run call empties the
 * contention map and brings back the Issue #612 false auto-pause. Before #1460 that was a convention on
 * the dispatcher-visible [PathReservationService]; now the method lives on the `internal`
 * kernel-side [RunEndContentionFlush], so `:dispatcher-agent` (and every module but `:core`) cannot
 * compile a call. The live read the dispatcher needs is [ContentionQuery], which stays public.
 *
 * Four checks, so a move back fails here and not in a run:
 * 1. [PathReservationService] has no `flushUnresolvedConflicts` member.
 * 2. [DefaultPathReservationService] has no public one: it does not implement [RunEndContentionFlush]
 *    (an override of an internal interface member stays public) but hands out the internal
 *    [DefaultPathReservationService.runEndContentionFlush].
 * 3. [RunEndContentionFlush] is `internal`.
 * 4. No `:dispatcher-agent` main source names `flushUnresolvedConflicts` in code.
 */
class FlushUnresolvedConflictsReachTest {
	@Test
	fun `the dispatcher-visible service has no flush member`() {
		val members = PathReservationService::class.java.methods.map { it.name }

		assertThat(members.filter { it == FLUSH }).isEmpty()
	}

	@Test
	fun `the service class has no public flush member`() {
		// An override of an internal interface member would stay public in the class (TSE review of
		// #1460): a cast to the class would reach it from any module.
		val publicFlush =
			DefaultPathReservationService::class.members.filter {
				it.name == FLUSH && it.visibility == KVisibility.PUBLIC
			}

		assertThat(publicFlush.map { it.name }).isEmpty()
	}

	@Test
	fun `the kernel-side flush interface is internal to core`() {
		assertThat(RunEndContentionFlush::class.visibility).isEqualTo(KVisibility.INTERNAL)
	}

	@Test
	fun `no dispatcher-agent main source calls the flush`() {
		val root = SourceScan.directory("../dispatcher-agent/src/main/kotlin", "dispatcher-agent/src/main/kotlin")
		val files = SourceScan.kotlinFiles(root)
		val hits =
			files.filter { file ->
				SourceScan.codeLines(file.readLines()).any { line -> Regex("\\b$FLUSH\\b").containsMatchIn(line) }
			}

		assertThat(files.size, "dispatcher-agent main files scanned").isGreaterThan(0)
		assertThat(hits.map { it.name }).isEmpty()
	}

	private companion object {
		const val FLUSH = "flushUnresolvedConflicts"
	}
}
