/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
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
 * Allow-list tripwire for Issue #1152 (SP5 — Goal 1B): reservation targets are chosen in exactly
 * one place, and the production classes that may reach the target-selection machinery are
 * enumerated here.
 *
 * Four facts are pinned over the production sources of `:core` and `:dispatcher-agent`:
 *
 * 1. **Who calls the reservation/target API.** [ALLOWED_TARGET_API_CALLERS] — a new class calling
 *    `reservePath`, `reservePathToAnyNextSemaphore`, `findReservationTargetCandidates` or
 *    `isPathToAnyNextSemaphoreAvailable` fails this test until it is argued for and listed.
 *    `EntryJourneyPicker` (#1301) is listed as a read-only, pre-run reader of the structure for the
 *    prompt's worked example; it chooses no train's target.
 * 2. **Who stores a [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService].**
 *    [ALLOWED_SERVICE_HOLDERS] — `InOutWorker`, `MultiTrainLoop`, `Train`, `DefaultNetworkActuatorPort`
 *    and `RegistryPartialRouteReleaser` reach the service directly, each for its own reason; the three
 *    DI wiring files construct and hand out the service without ever choosing a target themselves.
 *    Since Issue #1460 no second door into the kernel exists: the four-condition interlocking
 *    facade, which held the service beside the port, was deleted.
 *    `DefaultNetworkPerceptionPort` (Issue #1469) reads the service at capture time for
 *    `signalClearedFor` only: a per-semaphore read of the cleared-signal ledger, never a target choice.
 * 3. **Who reads [cz.vutbr.fit.interlockSim.sim.BlockInputObservation.candidateTargets] in
 *    production.** [ALLOWED_CANDIDATE_TARGET_FILES] — the vocabulary itself
 *    (`DispatchObservation.kt`), the shell that reports it (`ShuntingLoop.kt`), and the single
 *    selection seam (`ReservationTargetPolicy.kt`). A new dispatcher that selects with
 *    `input.candidateTargets.firstOrNull { … }` fails here: selecting from the raw list is a
 *    second opinion about which route to set; it must go through `ReservationTargetPolicy.pick` —
 *    in practice through `chosenTargetName`.
 * 4. **Who calls `NetworkActuatorPort.requestRoute`** (SP3.1 #1456 Q9, Issue #1459).
 *    [ALLOWED_REQUEST_ROUTE_CALLERS] — since Issue #1480 the one executor of the low-level drain,
 *    `NetworkCommandExecutor`, which every arm's commands reach (`DispatchDecisionApplier`, the
 *    synchronous wiring and the CI twins), plus `applyToolDrivenToActuator` (`ToolDrivenDecisions`), the
 *    shared helper of the decision subtypes with no command form. Both run at the control-step drain
 *    on the simulation thread; the routing and dispatcher threads post commands and never call it.
 *
 * The point is not that any list is short but that none of them can grow silently: every new
 * entry is a second opinion about which route to set, which is exactly what this sub-project
 * removed.
 *
 * Scope and shape notes:
 * - Sources are identified by their canonical path (`module/source-root/…`), so a new file that
 *   merely copies an allow-listed *name* into another package or module does not smuggle itself
 *   into any list.
 * - `:desktop-ui` is the composition root (it wires the service into `RegistryPartialRouteReleaser`)
 *   and the declaring package `context/navigation` implements the API itself, so both are out of
 *   scope. Only code is examined (comments, trailing comments and string literals stripped by
 *   [cz.vutbr.fit.interlockSim.testutil.SourceScan.codeLines]) — KDoc may name the API and the
 *   vocabulary freely, and so may a quoted string: a name inside a string literal is not a call
 *   either (the reflection-level circumvention caveat below still applies).
 * - The scans are line-based heuristics. A declaration split across lines, an alias import or a
 *   reflection-level circumvention can slip past a single line; the type-annotation, generic and
 *   getter patterns below cover the spellings this codebase actually uses, and every new one has
 *   to be argued for here.
 *
 * @since Issue #1152 (SP5 — Goal 1B)
 */
@DisplayName("Target selection has one entry (allow-list tripwire, Issue #1152)")
class TargetSelectionSingleEntryTest {
	private companion object {
		/**
		 * Production source roots: the canonical repository-relative path (which is also the
		 * repository-root spelling) mapped to the alternative spelling that applies when Gradle
		 * runs the tests from a module directory; the first existing spelling wins.
		 * [SCANNED_SOURCES] fails loudly when a label resolves to nothing or scans empty.
		 */
		val SOURCE_ROOTS =
			mapOf(
				"core/src/commonMain/kotlin" to "src/commonMain/kotlin",
				"core/src/jvmMain/kotlin" to "src/jvmMain/kotlin",
				"dispatcher-agent/src/main/kotlin" to "../dispatcher-agent/src/main/kotlin"
			)

		/** The declaring/implementing package: it *is* the reservation API. */
		const val DECLARING_PACKAGE_PATH = "context/navigation"

		val TARGET_API_CALL =
			Regex(
				"""\.(reservePath|reservePathToAnyNextSemaphore|findReservationTargetCandidates""" +
					"""|isPathToAnyNextSemaphoreAvailable)\("""
			)

		/**
		 * Every way a production class stores or hands out the service: a `val`/`var` property or a
		 * parameter typed as the service, a `scope.get<…>`/`scoped<…>` lookup, and the accessor
		 * getter. Result-type mentions (`is PathReservationService.ReservationResult.X`) are *not*
		 * handle sightings and do not match.
		 */
		val SERVICE_HANDLE =
			Regex(""":\s*PathReservationService\b|<\s*PathReservationService\b|getPathReservationService\(\)""")

		/** A call of the port's route request (the declaration `fun requestRoute(` does not match). */
		val REQUEST_ROUTE_CALL = Regex("""\.requestRoute\(""")

		/** Reads (and the one declaration) of the `candidateTargets` vocabulary. */
		val CANDIDATE_TARGET_READ = Regex("""\bcandidateTargets\b""")

		val ALLOWED_TARGET_API_CALLERS =
			setOf(
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/ports/DefaultNetworkActuatorPort.kt",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/InOutWorker.kt",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/MultiTrainLoop.kt",
				// Stall deferral only (#1675): reads the next targets of a waiting train at the 180 s horizon and at
				// its re-checks, to find who blocks each of its routes. It never reserves and never selects a route.
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/PlannedRunStallDeferral.kt",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/ShuntingLoop.kt",
				// Prompt example only (#1301): reads the candidate list once, before the run starts, with no
				// owner, to render the structural worked example in the system prompt. It never reserves and
				// never selects a route for a train — the live pick stays ReservationTargetPolicy.pick.
				"dispatcher-agent/src/main/kotlin/cz/vutbr/fit/interlockSim/dispatcher/agents/EntryJourneyPicker.kt"
			)

		val ALLOWED_SERVICE_HOLDERS =
			setOf(
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/di/CoreModule.kt",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/context/DefaultSimulationContext.kt",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/context/SimulationEnvironment.kt",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/ports/DefaultNetworkActuatorPort.kt",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/ports/DefaultNetworkPerceptionPort.kt",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/InOutWorker.kt",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/MultiTrainLoop.kt",
				"dispatcher-agent/src/main/kotlin/cz/vutbr/fit/interlockSim/dispatcher/RegistryPartialRouteReleaser.kt",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/Train.kt"
			)

		/**
		 * The production callers of `requestRoute` (#1456 Q9): all run at the drain on the simulation thread.
		 * Since Issue #1480 the appliers reach it through the drain's executor.
		 */
		val ALLOWED_REQUEST_ROUTE_CALLERS =
			setOf(
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/command/NetworkCommandExecutor.kt",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/ToolDrivenDecisions.kt"
			)

		val ALLOWED_CANDIDATE_TARGET_FILES =
			setOf(
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/DispatchObservation.kt",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/ReservationTargetPolicy.kt",
				// Membership and toward-exit check only (#1378, #1461): the one target guard, admits; it
				// never selects a target — the pick it names comes from ReservationTargetPolicy.eligibleTarget.
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/RouteRequestAdmission.kt",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/ShuntingLoop.kt"
			)

		/**
		 * Every in-scope production file as `label/…` → its code lines, scanned once for the whole
		 * class; comments are stripped here ([SourceScan.codeLines]) so the assertions just
		 * pattern-match.
		 */
		val SCANNED_SOURCES: Map<String, List<String>> by lazy {
			SOURCE_ROOTS
				.flatMap { (label, moduleDirSpelling) ->
					val root = SourceScan.directory(moduleDirSpelling, label)
					SourceScan
						.kotlinFiles(root)
						.filterNot { file ->
							file.relativeTo(root).invariantSeparatorsPath.contains(DECLARING_PACKAGE_PATH)
						}.map { file ->
							label + "/" + file.relativeTo(root).invariantSeparatorsPath to
								SourceScan.codeLines(file.readLines())
						}.toList()
				}.toMap()
		}

		/** `true` when any line of [code] contains [pattern]. */
		fun anyMatch(
			pattern: Regex,
			code: List<String>
		): Boolean = code.any { line -> pattern.containsMatchIn(line) }
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("every production source root resolves and is scanned")
	fun scansEveryProductionSourceRoot() {
		for (label in SOURCE_ROOTS.keys) {
			assertThat(
				SCANNED_SOURCES.keys.count { key -> key.startsWith("$label/") },
				"files scanned under $label"
			).isGreaterThan(0)
		}
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("only allow-listed classes call the reservation target API")
	fun onlyAllowListedClassesCallTheTargetApi() {
		assertThat(matchingFiles(TARGET_API_CALL), "callers of the reservation target API")
			.isEqualTo(ALLOWED_TARGET_API_CALLERS)
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("only allow-listed classes store a PathReservationService")
	fun onlyAllowListedClassesHoldTheService() {
		assertThat(matchingFiles(SERVICE_HANDLE), "holders of a PathReservationService handle")
			.isEqualTo(ALLOWED_SERVICE_HOLDERS)
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("only allow-listed files read candidateTargets")
	fun onlyAllowListedFilesReadCandidateTargets() {
		assertThat(matchingFiles(CANDIDATE_TARGET_READ), "readers of candidateTargets")
			.isEqualTo(ALLOWED_CANDIDATE_TARGET_FILES)
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("only the drain's executor and the shared tool helper call requestRoute")
	fun onlyTheDrainExecutorAndTheToolHelperCallRequestRoute() {
		assertThat(matchingFiles(REQUEST_ROUTE_CALL), "callers of NetworkActuatorPort.requestRoute")
			.isEqualTo(ALLOWED_REQUEST_ROUTE_CALLERS)
	}

	@Test
	@DisplayName("an API name in a trailing comment is not a call")
	fun trailingCommentIsNotACall() {
		val code = SourceScan.codeLines(listOf("\t\tval state = facade.state() // was facade.reservePath(a, b)"))

		assertThat(anyMatch(TARGET_API_CALL, code), "trailing-comment match").isFalse()
	}

	@Test
	@DisplayName("a call inside a block comment is not a call")
	fun blockCommentIsNotACall() {
		val code = SourceScan.codeLines(listOf("/* Former selection:", "\tval route = facade.reservePath(a, b)", "*/"))

		assertThat(anyMatch(TARGET_API_CALL, code), "block-comment match").isFalse()
	}

	@Test
	@DisplayName("a real call, a handle and a candidateTargets read are still seen")
	fun realCodeIsStillSeen() {
		val code =
			SourceScan.codeLines(
				listOf(
					"\t\tval route = facade.reservePath(a, b) // the one entry",
					"\tprivate val service: PathReservationService,",
					"\t\tval first = input.candidateTargets.firstOrNull()"
				)
			)

		assertThat(anyMatch(TARGET_API_CALL, code), "call").isTrue()
		assertThat(anyMatch(SERVICE_HANDLE, code), "handle").isTrue()
		assertThat(anyMatch(CANDIDATE_TARGET_READ, code), "read").isTrue()
	}

	/** Canonical in-scope paths whose code lines contain [pattern]. */
	private fun matchingFiles(pattern: Regex): Set<String> =
		SCANNED_SOURCES
			.filterValues { code -> anyMatch(pattern, code) }
			.keys
}
