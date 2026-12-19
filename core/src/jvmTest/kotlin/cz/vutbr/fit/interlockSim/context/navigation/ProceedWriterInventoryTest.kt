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
import cz.vutbr.fit.interlockSim.testutil.SourceScan
import org.junit.jupiter.api.Test

/**
 * The inventory of every proceed-aspect writer in `:core` commonMain (Issue #1484 row (a), ruling H1 change 2): the
 * signal of a live hold must not show a proceed aspect again, so every call that can write one asks the held-signal
 * marks first. This source scan lists each call site of the writing primitives with the gate that covers it. A new
 * call site fails here until it is gated and listed.
 *
 * Scanned primitives (code lines: a line that starts a comment or a KDoc line is skipped, a trailing `//` comment is
 * cut): `configureSemaphoreSignal(`, `setUpSpeed(`,
 * `clearSemaphoreForRoute(`, `.setUpPath(` and a direct aspect assignment (`.signal =` other than to STOP, or the
 * semaphore's own `signal = forSpeed`). Declarations (`fun …`) are not call sites.
 */
class ProceedWriterInventoryTest {
	private companion object {
		val ROOT_SPELLINGS =
			arrayOf(
				"src/commonMain/kotlin/cz/vutbr/fit/interlockSim",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim"
			)

		val WRITER =
			Regex(
				"configureSemaphoreSignal\\(|setUpSpeed\\(|clearSemaphoreForRoute\\(|\\.setUpPath\\(|" +
					"\\.signal\\s*=(?!=)\\s*+(?!Signal\\.STOP)|^\\s*signal\\s*=\\s*forSpeed"
			)

		/**
		 * Every allowed call site, as "file :: occurrences", with the gate that covers it. Counts are per file, so a
		 * second call in a listed file fails too.
		 */
		val ALLOWED: Map<String, Int> =
			mapOf(
				// Route setting: each branch asks ClearedSignalLedger.withholdProceed before it writes.
				"context/navigation/RouteSignalConfigurator.kt" to 6,
				// A switch (DynamicRailSwitch.setUpPath) and a track block (block reservation): no signal is written.
				"context/navigation/SwitchConfigurator.kt" to 1,
				"context/navigation/CandidateCommitter.kt" to 1,
				// The InOut delegates to its inSemaphore; no code calls DynamicInOut.setUpPath (route setting clears the
				// inSemaphore through RouteSignalConfigurator.configureInOutInSemaphore, which is gated).
				"objects/cells/DynamicInOut.kt" to 1,
				// The semaphore's own primitives: setUpPath -> setUpSpeed -> the aspect.
				"objects/cells/DynamicRailSemaphore.kt" to 2,
				// The legacy path set-up: setUpSemaphores asks HeldSignalMarks.isHeldSignal; the other call reserves a
				// track facility.
				"objects/paths/AbstractPath.kt" to 2,
				// The actuator's setSignalAspect: a proceed write on a held signal returns false.
				"ports/DefaultNetworkActuatorPort.kt" to 1,
				// The end of a hold: EnvHoldWorld.reclearForRoute asks HeldSignalMarks.isHeldSignal first.
				"ports/HoldWorld.kt" to 1,
				// The definition behind every configureSemaphoreSignal call above.
				"context/DefaultSimulationContext.kt" to 1
			)
	}

	/** [line] without a trailing `//` comment; empty for a comment or KDoc line. */
	private fun codePart(line: String): String {
		val trimmed = line.trimStart()
		if (trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*")) return ""
		return line.substringBefore("//")
	}

	@Test
	fun `every proceed writer of core commonMain is listed with its gate`() {
		val root = SourceScan.directory(*ROOT_SPELLINGS)
		val found =
			SourceScan
				.kotlinFiles(root)
				.associate { file ->
					val count =
						file.readLines().map(::codePart).count { line ->
							!line.contains("fun ") && WRITER.containsMatchIn(line)
						}
					file.relativeTo(root).invariantSeparatorsPath to count
				}.filterValues { it > 0 }

		assertThat(found.toSortedMap()).isEqualTo(ALLOWED.toSortedMap())
	}
}
