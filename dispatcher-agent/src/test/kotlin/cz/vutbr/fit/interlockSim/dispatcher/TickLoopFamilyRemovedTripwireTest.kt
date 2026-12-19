/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1620): the DispatchTickLoop family and ActuatorCommandQueue stay removed.
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEmpty
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Tripwire of Issue #1620 (Goal 9B SP6.6, `Goal9ARemovedSymbolsTripwireTest` style): the Goal 10 reference loop
 * (`DispatchTickLoop`), the members of its family and the old cross-thread `ActuatorCommandQueue` stay removed. One
 * run has one commit point, the `:core` low-level queue (ADR part 1 §1).
 *
 * Four checks:
 * 1. **No class on the classpath.** No removed fully qualified name loads (the `:dispatcher-agent` main output and
 *    everything it depends on are on this test's classpath).
 * 2. **No type of a removed name, in main or test sources.** No Kotlin file of any source set of any module declares
 *    a class, interface, object or type alias with the simple name of a removed type. `RunOutcome` and
 *    `FailureReason` are left out of this check: `RunOutcome` is also the kept run-completion enum of `:desktop-ui`
 *    and a private name of some tests; check 1 covers the removed ones.
 * 3. **No live mention of the two central names in main sources.** A main source names `DispatchTickLoop` or
 *    `ActuatorCommandQueue` only inside backticks, as history; never in code or as a KDoc link, so no stale
 *    "see [Foo]" outlives its class.
 * 4. **No KDoc link to a removed type, in main or test sources.** No link target names a removed type: by its fully
 *    qualified name for every removed type, and by its simple name as any segment of the target for the names check 2
 *    covers (`RunOutcome` and `FailureReason` have kept homonyms, so only their removed fully qualified names count).
 *    Text inside backticks is no link and is skipped.
 *
 * Like every tripwire in this repository it fails and never fixes.
 *
 * @since Issue #1620 (Goal 9B SP6.6)
 */
class TickLoopFamilyRemovedTripwireTest {
	private companion object {
		const val DISPATCHER = "cz.vutbr.fit.interlockSim.dispatcher"

		/** Fully qualified names of the removed types. */
		val REMOVED_TYPES: List<String> =
			listOf(
				"$DISPATCHER.DispatchTickLoop",
				"$DISPATCHER.ActuatorCommandQueue",
				"$DISPATCHER.RuleBasedEmissionStrategy",
				"$DISPATCHER.agents.TerminalFallbackGuard",
				"$DISPATCHER.agents.RunOutcome",
				"$DISPATCHER.agents.FailureReason",
				"$DISPATCHER.agents.TickBudget",
				"$DISPATCHER.agents.PausedClockTickBudget",
				"$DISPATCHER.agents.DeadlineTickBudget",
				"$DISPATCHER.agents.NoTimeoutBudget"
			)

		/** Simple names that check 2 covers: the removed types without a kept homonym. */
		val DECLARATION_CHECKED: List<String> =
			REMOVED_TYPES.map { it.substringAfterLast('.') } - setOf("RunOutcome", "FailureReason")

		/** The names check 3 keeps out of main sources outside backticks. */
		val CENTRAL_NAMES: List<String> = listOf("DispatchTickLoop", "ActuatorCommandQueue")

		val SKIPPED_DIRECTORIES =
			setOf("build", ".git", ".gradle", ".kotlin", ".idea", ".worktrees", ".claude", "node_modules")

		val BACKTICK_SPAN = Regex("`[^`]*`")

		/** A KDoc link target: the text of a `[...]` span without whitespace or nested brackets. */
		val LINK_TARGET = Regex("""\[([^\[\]\s]+)]""")

		/** Whether the KDoc link [target] names a removed type (see check 4 of the class KDoc). */
		fun linksRemovedType(target: String): Boolean =
			REMOVED_TYPES.any { target == it || target.startsWith("$it.") } ||
				target.split('.').any { it in DECLARATION_CHECKED }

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

	@Test
	fun `no removed type is on the classpath`() {
		val loadable = REMOVED_TYPES.filter { runCatching { Class.forName(it, false, javaClass.classLoader) }.isSuccess }

		assertThat(loadable, name = "removed types that still load").isEmpty()
	}

	@Test
	fun `no main or test source declares a type of a removed name`() {
		val declaration =
			Regex("""\b(class|interface|object|typealias)\s+(${DECLARATION_CHECKED.joinToString("|")})\b""")
		val found =
			sourceSets.flatMap { (set, _) ->
				kotlinFiles(set)
					.flatMap { file ->
						file.readLines().withIndex().filter { declaration.containsMatchIn(it.value) }.map {
							"${file.relativeTo(root)}:${it.index + 1}: ${it.value.trim()}"
						}
					}.toList()
			}

		assertThat(found, name = "declarations of a removed type").isEmpty()
	}

	@Test
	fun `main sources name the old loop and queue only in backticks`() {
		val name = Regex("""\b(${CENTRAL_NAMES.joinToString("|")})\b""")
		val found =
			sourceSets.filter { it.second }.flatMap { (set, _) ->
				kotlinFiles(set)
					.flatMap { file ->
						file.readLines().withIndex().filter { name.containsMatchIn(it.value.replace(BACKTICK_SPAN, "")) }.map {
							"${file.relativeTo(root)}:${it.index + 1}: ${it.value.trim()}"
						}
					}.toList()
			}

		assertThat(found, name = "live mentions of a removed name in main sources").isEmpty()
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
}
