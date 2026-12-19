/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1617): the classes whose only production user was the DispatchTickLoop stay removed.
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Tripwire of Issue #1617 (Goal 9B SP6.7, `TickLoopFamilyRemovedTripwireTest` style): the Goal 10 classes whose
 * only production user was the reference loop removed by #1620 stay removed. Each had no other home:
 * - `ConflictHintLatch` fed conflict reasons into affordances (option (a) of the C7 ruling, #827); no production
 *   loop built an `AffordanceAnnotator`, so no model ever read it. The hints a model reads are #1443 part (b) work.
 * - `AffordanceAnnotator` and its candidate source `ActionCandidateEnumerator` pre-validated a candidate menu; on
 *   the LLM path the in-turn pre-check of each tool does that (ADR part 2 §2.3).
 * - `DispatcherPreferenceStore` counted actions per author and latched `c7Clean`; both live in the run record of
 *   #1476 (`DispatcherRunSnapshot.actionsByAuthor`, `DispatcherRunSnapshot.c7Clean` and `CleanRunRule`).
 *
 * Four checks:
 * 1. **No class on the classpath.** No removed fully qualified name loads (the `:dispatcher-agent` main output is on
 *    this test's classpath).
 * 2. **No type of a removed name, in main or test sources.** No Kotlin file of any source set of any module declares
 *    a class, interface, object or type alias with a removed simple name.
 * 3. **No mention in main sources.** No main source names a removed simple name as a whole word, in code, KDoc or
 *    comments, so no stale "see [Foo]" outlives its class.
 * 4. **No KDoc link to a removed type, in main or test sources.** No link target names a removed type, by its fully
 *    qualified name or by its simple name as any segment of the target (check 3 already covers main sources; this
 *    one adds test sources). Text inside backticks is no link and is skipped.
 *
 * Like every tripwire in this repository it fails and never fixes.
 *
 * @since Issue #1617 (Goal 9B SP6.7)
 */
class TickLoopUsersRemovedTripwireTest {
	private companion object {
		const val AGENTS = "cz.vutbr.fit.interlockSim.dispatcher.agents"

		/** Fully qualified names of the removed types. */
		val REMOVED_TYPES: List<String> =
			listOf(
				"$AGENTS.ConflictHintLatch",
				"$AGENTS.AffordanceAnnotator",
				"$AGENTS.ActionCandidateEnumerator",
				"$AGENTS.DispatcherPreferenceStore"
			)

		val SIMPLE_NAMES: List<String> = REMOVED_TYPES.map { it.substringAfterLast('.') }

		val SKIPPED_DIRECTORIES =
			setOf("build", ".git", ".gradle", ".kotlin", ".idea", ".worktrees", ".claude", "node_modules")

		val BACKTICK_SPAN = Regex("`[^`]*`")

		/** A KDoc link target: the text of a `[...]` span without whitespace or nested brackets. */
		val LINK_TARGET = Regex("""\[([^\[\]\s]+)]""")

		/** Whether the KDoc link [target] names a removed type (see check 4 of the class KDoc). */
		fun linksRemovedType(target: String): Boolean =
			REMOVED_TYPES.any { target == it || target.startsWith("$it.") } ||
				target.split('.').any { it in SIMPLE_NAMES }

		fun findRepositoryRoot(): File =
			generateSequence(File("").absoluteFile) { it.parentFile }
				.firstOrNull { File(it, "settings.gradle.kts").isFile }
				?: error("Repository root (settings.gradle.kts) not found above ${File("").absolutePath}")
	}

	private val root: File by lazy { findRepositoryRoot() }

	/** Every source set directory (`<module>/src/<set>`) of every module, by whether it is a main source set. */
	private val sourceSets: List<Pair<File, Boolean>> by lazy {
		root
			.listFiles()
			.orEmpty()
			.filter { it.isDirectory && it.name !in SKIPPED_DIRECTORIES }
			.map { File(it, "src") }
			.filter { it.isDirectory }
			.flatMap { src -> src.listFiles().orEmpty().filter { it.isDirectory } }
			.map { it to (it.name == "main" || it.name.endsWith("Main")) }
	}

	private fun kotlinFiles(set: File): Sequence<File> = set.walkTopDown().filter { it.isFile && it.extension == "kt" }

	private fun linesMatching(
		sets: List<File>,
		pattern: Regex
	): List<String> =
		sets.flatMap { set ->
			kotlinFiles(set)
				.flatMap { file ->
					file.readLines().withIndex().filter { pattern.containsMatchIn(it.value) }.map {
						"${file.relativeTo(root)}:${it.index + 1}: ${it.value.trim()}"
					}
				}.toList()
		}

	@Test
	fun `no removed type is on the classpath`() {
		val loadable = REMOVED_TYPES.filter { runCatching { Class.forName(it, false, javaClass.classLoader) }.isSuccess }

		assertThat(loadable, name = "removed types that still load").isEmpty()
	}

	@Test
	fun `no main or test source declares a type of a removed name`() {
		val declaration = Regex("""\b(class|interface|object|typealias)\s+(${SIMPLE_NAMES.joinToString("|")})\b""")

		assertThat(linesMatching(sourceSets.map { it.first }, declaration), name = "declarations").isEmpty()
	}

	@Test
	fun `no main source names a removed type`() {
		val name = Regex("""\b(${SIMPLE_NAMES.joinToString("|")})\b""")

		assertThat(
			linesMatching(sourceSets.filter { it.second }.map { it.first }, name),
			name = "mentions of a removed type in main sources"
		).isEmpty()
	}

	@Test
	fun `no main or test source links a removed type in KDoc`() {
		val found =
			sourceSets.flatMap { (set, _) ->
				kotlinFiles(set)
					.flatMap { file ->
						file
							.readLines()
							.withIndex()
							.filter { line ->
								LINK_TARGET.findAll(line.value.replace(BACKTICK_SPAN, "")).any {
									linksRemovedType(it.groupValues[1])
								}
							}.map { "${file.relativeTo(root)}:${it.index + 1}: ${it.value.trim()}" }
					}.toList()
			}

		assertThat(found, name = "KDoc links to a removed type").isEmpty()
	}

	@Test
	fun `the scan is not vacuous`() {
		val mainFiles = sourceSets.filter { it.second }.flatMap { kotlinFiles(it.first).toList() }

		assertThat(mainFiles.any { it.name == "AgentLoopDriver.kt" }, name = "dispatcher-agent main scanned").isTrue()
		assertThat(mainFiles.any { it.name == "ActionAuthor.kt" }, name = "core commonMain scanned").isTrue()
	}
}
