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
import assertk.assertions.containsExactly
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.testutil.SourceScan
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Issue #1588 (PR 1, owner ruling R44): the route table in production. An arm that can send a V2 command or a hold
 * reads the table built at wiring (`buildRouteTable`); only the three rule-based wirings keep the empty table:
 *
 * - `wireSynchronousDispatcher` (`:core`), which takes no table at all;
 * - the planner-less `ExampleRegistry.wireDispatcherAgent` (the control arms, console and GUI), whose table is
 *   chosen in `desktop-ui/ArmRouteTable.kt` (`armRouteTableOf`);
 * - `:fast-sim`, which wires only `wireSynchronousDispatcher` and names no route table.
 *
 * The grep reads the code lines (comments and string literals stripped, [SourceScan.codeLines]) of every main source
 * set (`src/main`, `src/<target>Main`) of `:core`, `:dispatcher-agent`, `:desktop-ui` and `:fast-sim`, and pins the
 * spelling of the empty table to exactly one line in each of the two allowed files, inside the allowed function. It
 * covers the default parameters that used to hide the empty table (`wireInlineCommandSource`,
 * `DispatchDecisionApplier`, `RoutedPipeline`, `DefaultTrainLifecyclePort`, `ActionValidator`) and the explicit empty
 * table of `ExampleRegistry.replayFeederOf`. The scanned set is derived from the root's src-bearing directories
 * (`scannedModules`), minus the documented exclusions (`core-test` is the test-fixture library, its lagged seams
 * are test wiring; `buildSrc` holds the convention plugins), so a new module is scanned with no edit here and a
 * `src` tree can only exist scanned or documented. A checkout without `:fast-sim` main sources (an optional
 * module) skips the fast-sim-specific test by an assumption; the other tests hold without it.
 *
 * Deliberate holes (a per-line grep is not a parser): an `EMPTY` imported by name, or the empty table reached
 * through an alias, is not seen.
 *
 * It runs through its own task `:core:emptyRouteTableCheck` (excluded from `jvmTest`, which that task finalizes),
 * which declares every module's `src/` trees as inputs (the manner of `dtMaxSingleSiteCheck`).
 */
class EmptyRouteTableTripwireTest {
	/** The empty table, spelled in pieces so this file does not match itself. */
	private val emptyTable = Regex("\\bRouteTable\\s*\\.\\s*" + "EMPTY\\b")

	/** The repository root: the test runs with `core/` as its working directory. */
	private val root: File =
		listOf(File(".."), File("."))
			.map { it.canonicalFile }
			.first { File(it, "settings.gradle.kts").isFile }

	private fun isMainSourceSet(dir: File): Boolean = dir.name == "main" || dir.name.endsWith("Main")

	private fun mainSources(module: String): List<File> =
		File(root, "$module/src")
			.listFiles()
			.orEmpty()
			.filter { it.isDirectory && isMainSourceSet(it) }
			.flatMap(SourceScan::kotlinFiles)

	/** A src tree at the project root: the same trees the task takes as inputs, so the set the tripwire may scan. */
	private fun srcBearingModuleDirs(): List<File> =
		root.listFiles().orEmpty().filter { it.isDirectory && File(it, "src").isDirectory }

	/** [srcBearingModuleDirs] minus [documentedExclusions], sorted: exactly the modules [sites] scans. */
	private fun scannedModules(): List<String> =
		srcBearingModuleDirs().map { it.name }.filterNot(documentedExclusions::containsKey).sorted()

	private fun codeLinesOf(file: File): List<String> = SourceScan.codeLines(file.readLines())

	/** One spelling of the empty table: the file relative to the root and the 0-based line index. */
	private data class Site(
		val path: String,
		val line: Int
	)

	private fun sites(): List<Site> =
		scannedModules()
			.flatMap(::mainSources)
			.flatMap { file ->
				codeLinesOf(file)
					.withIndex()
					.filter { (_, code) -> emptyTable.containsMatchIn(code) }
					.map { Site(file.relativeTo(root).invariantSeparatorsPath, it.index) }
			}

	/** The 0-based line index of the first code line of [file] that holds [declaration]. */
	private fun lineOf(
		file: String,
		declaration: String
	): Int =
		codeLinesOf(File(root, file))
			.indexOfFirst { it.contains(declaration) }
			.also { check(it >= 0) { "$declaration not found in $file" } }

	@Test
	fun `the empty route table is spelled only in the two rule-based wiring files`() {
		val files = scannedModules().sumOf { mainSources(it).size }

		assertThat(files, name = "Kotlin main sources scanned").isGreaterThan(500)
		assertThat(sites().map { it.path }).containsExactly(SYNCHRONOUS_WIRING, ARM_ROUTE_TABLE)
	}

	@Test
	fun `the core spelling lies inside wireSynchronousDispatcher`() {
		val site = sites().single { it.path == SYNCHRONOUS_WIRING }
		val start = lineOf(SYNCHRONOUS_WIRING, "fun wireSynchronousDispatcher(")
		val next = lineOf(SYNCHRONOUS_WIRING, "fun wireInlineCommandSource(")

		assertThat(site.line in start until next, name = "line ${site.line + 1} in wireSynchronousDispatcher")
			.isEqualTo(true)
	}

	@Test
	fun `the desktop-ui spelling lies inside armRouteTableOf, the planner-less arm's choice`() {
		val site = sites().single { it.path == ARM_ROUTE_TABLE }
		val start = lineOf(ARM_ROUTE_TABLE, "fun armRouteTableOf(")

		assertThat(site.line, name = "line of the empty table").isGreaterThan(start)
		assertThat(
			codeLinesOf(File(root, ARM_ROUTE_TABLE)).count { it.contains("fun ") },
			name = "functions in ArmRouteTable.kt"
		).isEqualTo(1)
	}

	@Test
	fun `every src tree at the root belongs to a scanned module or a documented exclusion`() {
		val dirs = srcBearingModuleDirs().map { it.name }

		assertThat(dirs, name = "directories with a src tree")
			.containsExactlyInAnyOrder(*(scannedModules() + documentedExclusions.keys).toTypedArray())
	}

	@Test
	fun `fast-sim wires only the synchronous rule-based dispatcher and names no route table`() {
		assumeTrue(
			File(root, "fast-sim/src").isDirectory,
			":fast-sim main sources are absent; this checkout pins nothing about them"
		)

		val code = mainSources("fast-sim").flatMap(::codeLinesOf)

		assertThat(code.filter { it.contains("wireSynchronousDispatcher(") }, name = "synchronous wirings").isNotEmpty()
		assertThat(
			code.filter { line -> FAST_SIM_FORBIDDEN.any { line.contains(it) } },
			name = "route-table or V2-capable wiring in :fast-sim"
		).isEmpty()
	}

	private fun fastSimBuildFile(): File = File(root, "fast-sim/build.gradle.kts")

	private companion object {
		/** The src trees that are not scanned modules, and why: documented, so a new module cannot hide inside one. */
		private val documentedExclusions: Map<String, String> =
			mapOf(
				"buildSrc" to "the Gradle convention plugins",
				"core-test" to "the test-fixture library; its lagged seams are test wiring"
			)

		const val SYNCHRONOUS_WIRING =
			"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/SynchronousDispatcherWiring.kt"
		const val ARM_ROUTE_TABLE = "desktop-ui/src/main/kotlin/cz/vutbr/fit/interlockSim/ArmRouteTable.kt"

		/** What a `:fast-sim` wiring must not name: a route table, the table entry or a V2-capable arm wiring. */
		val FAST_SIM_FORBIDDEN =
			listOf("RouteTable", "buildRouteTable", "wireInlineCommandSource", "armCommandExecution")
	}
}
