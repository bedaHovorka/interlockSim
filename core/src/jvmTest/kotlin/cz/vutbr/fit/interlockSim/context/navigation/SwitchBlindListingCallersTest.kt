/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.11 (#1466): callers of the switch-blind listing.
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.testutil.SourceScan
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * Allow-list tripwire for Issue #1466 (Goal 9B SP3.11): every search over the topology goes through the
 * cached, budgeted switch-constrained search (1B-SP4 D2), so the production code that still calls the
 * switch-blind, unbounded [TopologyNavigator.findAllTopologicalPaths] is listed here with its reason.
 *
 * - **`:core` main has none.** The default body of [TopologyNavigator.findShortestTopologicalDistance]
 *   (its one implementation overrides it with a Dijkstra search) and the navigator's `findCandidatePaths`
 *   (no production caller and none planned by an open issue) were the last two; both are gone.
 * - **`:core-test` main is in scope** although it ships no production code: it is a main source set that
 *   every module's tests share, so an unbounded listing added there spreads into many suites unseen.
 *   [ALLOWED_CALLERS] lists its one caller with the reason.
 *
 * Every main source root of every module is scanned (comments and string literals stripped by
 * [SourceScan.codeLines]); the declaration lines (`fun findAllTopologicalPaths(`) are not calls. A line-based
 * heuristic, like the other source tripwires: a call split as `findAllTopologicalPaths` and `(` on two
 * lines slips past.
 */
@DisplayName("Callers of the switch-blind listing are listed (tripwire, Issue #1466)")
class SwitchBlindListingCallersTest {
	private companion object {
		/**
		 * Main source roots: the canonical repository-relative path mapped to its spelling when Gradle runs
		 * the tests from the `core` directory; the first existing spelling wins. Hand-listed: a new module
		 * or source set must be added here, or the scan does not see it.
		 */
		val SOURCE_ROOTS =
			mapOf(
				"core/src/commonMain/kotlin" to "src/commonMain/kotlin",
				"core/src/jvmMain/kotlin" to "src/jvmMain/kotlin",
				"core/src/nativeMain/kotlin" to "src/nativeMain/kotlin",
				"core-test/src/commonMain/kotlin" to "../core-test/src/commonMain/kotlin",
				"core-test/src/jvmMain/kotlin" to "../core-test/src/jvmMain/kotlin",
				"dispatcher-agent/src/main/kotlin" to "../dispatcher-agent/src/main/kotlin",
				"desktop-ui/src/main/kotlin" to "../desktop-ui/src/main/kotlin",
				"fast-sim/src/linuxX64Main/kotlin" to "../fast-sim/src/linuxX64Main/kotlin"
			)

		/** A call, or a function reference (`navigator::findAllTopologicalPaths`) that a call site can take. */
		val LISTING_CALL = Regex("""\bfindAllTopologicalPaths\s*\(|::findAllTopologicalPaths\b""")
		val LISTING_DECLARATION = Regex("""\bfun\s+findAllTopologicalPaths\s*\(""")

		/** The files allowed to call the listing, each with its reason. */
		val ALLOWED_CALLERS: Map<String, String> =
			mapOf(
				"core-test/src/jvmMain/kotlin/cz/vutbr/fit/interlockSim/testutil/ShuntingLoopLookups.kt" to
					"test utility: topologicalPathBlocks lists the switch-blind paths on vyhybna.xml for " +
					"navigation tests whose subject is the switch-blind candidate set"
			)

		/** Every main source file as `label/…` → its code lines. */
		val SCANNED_SOURCES: Map<String, List<String>> by lazy {
			SOURCE_ROOTS
				.flatMap { (label, moduleDirSpelling) ->
					val root = SourceScan.directory(moduleDirSpelling, label)
					SourceScan.kotlinFiles(root).map { file ->
						label + "/" + file.relativeTo(root).invariantSeparatorsPath to
							SourceScan.codeLines(file.readLines())
					}
				}.toMap()
		}

		fun callsTheListing(code: List<String>): Boolean =
			code.any { line -> LISTING_CALL.containsMatchIn(line) && !LISTING_DECLARATION.containsMatchIn(line) }
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("every main source root resolves and is scanned")
	fun scansEveryMainSourceRoot() {
		for (label in SOURCE_ROOTS.keys) {
			assertThat(SCANNED_SOURCES.keys.count { it.startsWith("$label/") }, "files scanned under $label")
				.isGreaterThan(0)
		}
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("only the listed files call findAllTopologicalPaths")
	fun onlyListedFilesCallTheSwitchBlindListing() {
		val callers = SCANNED_SOURCES.filterValues(::callsTheListing).keys

		assertThat(callers, "callers of findAllTopologicalPaths").isEqualTo(ALLOWED_CALLERS.keys)
	}

	@Test
	@DisplayName("the navigator offers no switch-blind candidate listing")
	fun navigatorHasNoFindCandidatePaths() {
		val members = TopologyNavigator::class.java.methods.filter { it.name == "findCandidatePaths" }

		assertThat(members, "TopologyNavigator.findCandidatePaths").isEmpty()
	}

	@Test
	@DisplayName("a declaration and a comment are not calls, a call and a function reference are")
	fun scannerSeesCallsOnly() {
		val declaration = SourceScan.codeLines(listOf("\toverride fun findAllTopologicalPaths("))
		val comment = SourceScan.codeLines(listOf("\tval x = 1 // was findAllTopologicalPaths(a, b)"))
		val call = SourceScan.codeLines(listOf("\t\t.findAllTopologicalPaths(start, target)"))
		val reference = SourceScan.codeLines(listOf("\t\tval listing = navigator::findAllTopologicalPaths"))

		assertThat(callsTheListing(declaration), "declaration").isFalse()
		assertThat(callsTheListing(comment), "comment").isFalse()
		assertThat(callsTheListing(call), "call").isTrue()
		assertThat(callsTheListing(reference), "function reference").isTrue()
	}
}
