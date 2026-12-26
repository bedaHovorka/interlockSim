/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.architecture

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThan
import assertk.assertions.isTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Removal tripwire of Goal 9B SP3.5 (Issue #1460): the second door into the routing kernel stays
 * closed. `DefaultInterlockingFacade` held its own four-condition reservation path beside the one
 * kernel entry (`PathReservationService.reservePath` behind `DefaultNetworkActuatorPort.requestRoute`);
 * #1460 deleted it with its public interface and the `ConditionFailed` refusal that only it produced
 * (owner ruling O1, #1456 Q4, #1463).
 *
 * `Goal9ARemovedSymbolsTripwireTest` covers the Goal 9A symbols only; these are Goal 10 symbols, so
 * they are pinned here with the same two checks:
 * 1. **No class on the classpath** ([REMOVED_CLASSES], binary names, so nested classes use `$`).
 *    The `:core` jvm main output is on this test's classpath; `AppliedOutcome` lives in
 *    `:dispatcher-agent`, which is not, so its `ConditionFailed` is held by check 2 alone.
 * 2. **No main-source mention** ([REMOVED_NAMES]): no file of a main source set of any module names
 *    one of them as a whole word, code, KDoc and comments alike. Test sources are not scanned. The
 *    counter keys `ApplyFailureCode.CONDITION_FAILED` and `FailedReservationKind.CONDITION_FAILED` were
 *    deleted by #1464; `LegacyDenialNameCompatibilityTest` and `FailedReservationKindTest` hold them gone
 *    (enum entries, so no class check applies).
 *
 * It fails and never fixes.
 */
class InterlockingFacadeRemovedTripwireTest {
	private companion object {
		/** Binary names of the removed classes. */
		val REMOVED_CLASSES: List<String> =
			listOf(
				"cz.vutbr.fit.interlockSim.sim.InterlockingFacade",
				"cz.vutbr.fit.interlockSim.sim.DefaultInterlockingFacade",
				"cz.vutbr.fit.interlockSim.sim.InterlockingFacade\$RouteResponse",
				"cz.vutbr.fit.interlockSim.sim.RouteResponse\$DenialCause\$ConditionFailed",
				"cz.vutbr.fit.interlockSim.ports.RouteRequestResult\$ConditionFailed",
				// Issue #1464: the facade's internal successor and its mapping merged into
				// ports.ReservationResultMapping (toRouteRequestResult).
				"cz.vutbr.fit.interlockSim.sim.RouteResponse",
				"cz.vutbr.fit.interlockSim.sim.ReservationResultMappingKt"
			)

		/**
		 * Whole-word names no main source may carry. `ConditionFailed` covers the refusal in all
		 * three result types (`DenialCause`, `RouteRequestResult`, `AppliedOutcome`) and every arm
		 * that consumed it; `handleRequestRouteConditionFailed` is the applier branch.
		 */
		val REMOVED_NAMES: List<String> =
			listOf(
				"InterlockingFacade",
				"DefaultInterlockingFacade",
				"requestRouteByEndpoints",
				"lockRouteAtomic",
				"ConditionFailed",
				"handleRequestRouteConditionFailed"
			)

		val SKIPPED_DIRECTORIES =
			setOf("build", ".git", ".gradle", ".kotlin", ".idea", ".worktrees", ".claude", "node_modules")

		fun findRepositoryRoot(): File =
			generateSequence(File("").absoluteFile) { it.parentFile }
				.firstOrNull { File(it, "settings.gradle.kts").isFile }
				?: error("Repository root (settings.gradle.kts) not found above ${File("").absolutePath}")
	}

	private val root: File by lazy { findRepositoryRoot() }

	/** Every `.kt` file of a main source set (`src/main`, `src/<target>Main`) of every module. */
	private val mainSources: List<File> by lazy {
		root
			.listFiles()
			.orEmpty()
			.filter { it.isDirectory && it.name !in SKIPPED_DIRECTORIES }
			.map { File(it, "src") }
			.filter { it.isDirectory }
			.flatMap { src ->
				src.listFiles().orEmpty().filter { it.isDirectory && (it.name == "main" || it.name.endsWith("Main")) }
			}.flatMap { sourceSet -> sourceSet.walkTopDown().filter { it.isFile && it.extension == "kt" } }
	}

	@Test
	fun `no removed facade class is on the classpath`() {
		val loadable =
			REMOVED_CLASSES.filter { name ->
				runCatching { Class.forName(name, false, javaClass.classLoader) }.isSuccess
			}

		assertThat(loadable.map { "$it (removed by #1460) still loads" }).isEmpty()
	}

	@Test
	fun `no main source names a removed facade symbol`() {
		val hits =
			mainSources.flatMap { file ->
				file.readLines().withIndex().flatMap { (index, line) ->
					REMOVED_NAMES.filter { Regex("\\b$it\\b").containsMatchIn(line) }.map { name ->
						"${file.relativeTo(root).path}:${index + 1}: $name"
					}
				}
			}

		assertThat(hits).isEmpty()
	}

	@Test
	fun `the scan is not vacuous`() {
		assertThat(mainSources.size).isGreaterThan(MIN_SCANNED_FILES)
		assertThat(mainSources.any { it.name == "DefaultNetworkActuatorPort.kt" }).isTrue()
		assertThat(mainSources.any { it.name == "CoreModule.kt" }).isTrue()
		assertThat(mainSources.any { it.name == "SharedSimulationTestScopesModule.kt" }).isTrue()
		assertThat(mainSources.any { it.name == "DispatchDecisionApplier.kt" }).isTrue()
		assertThat(mainSources.any { it.name == "CompactTextRenderer.kt" }).isTrue()
	}
}

/** Main sources scanned at least; `:core` commonMain alone holds several hundred files. */
private const val MIN_SCANNED_FILES = 200
