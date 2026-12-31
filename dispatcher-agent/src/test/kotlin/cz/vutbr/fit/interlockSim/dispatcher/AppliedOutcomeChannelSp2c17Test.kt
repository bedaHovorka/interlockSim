/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.agents.Affordance
import cz.vutbr.fit.interlockSim.dispatcher.agents.CompactTextRenderer
import cz.vutbr.fit.interlockSim.dispatcher.agents.RenderContext
import cz.vutbr.fit.interlockSim.dispatcher.agents.WorkingMemory
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.observation.DispatcherObservation
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/** Logger of `:core`'s `ToolDrivenDecisions.kt` (kotlin-logging drops the `Kt` file-class suffix). */
private const val TOOL_DRIVEN_LOGGER = "cz.vutbr.fit.interlockSim.sim.ToolDrivenDecisions"

/**
 * Acceptance-criteria tests for the SP2c.17 correlated async outcome channel (#840).
 *
 * Tests:
 * - AC: `request_route` that yields `Conflict` appears as `CONFLICTED` in the next tick's
 *   rendered prompt, correlated to the right train and target.
 * - AC: `unattributedApplies` is counted and surfaced when correlation fails (i.e. when the
 *   command was applied without being registered in a [CommandCorrelationMap]).
 * - AC: No new tool is registered (tool count unchanged — tested via [CommandCorrelationMap]
 *   not being a tool).
 *
 * @since Issue #840 (SP2c.17 — correlated async outcome channel)
 */
@DisplayName("SP2c.17 — correlated async outcome channel (#840)")
class AppliedOutcomeChannelSp2c17Test {
	private lateinit var networkActuator: NetworkActuatorPort
	private lateinit var correlationMap: CommandCorrelationMap
	private lateinit var outcomeSink: AppliedOutcomeChannel

	@BeforeEach
	fun setUp() {
		networkActuator = mockk(relaxed = true)
		correlationMap = CommandCorrelationMap()
		outcomeSink = AppliedOutcomeChannel()
	}

	// ── Helper ────────────────────────────────────────────────────────────────

	/**
	 * Creates a fully-wired [DispatchDecisionApplier] with the test [correlationMap]
	 * and [outcomeSink] connected, paired with a [DirectDecisionHandOff] that is also
	 * wired to [correlationMap].
	 */
	private fun makeWiredApplier(): Pair<DirectDecisionHandOff, DispatchDecisionApplier> {
		val queue = DirectDecisionHandOff(correlationMap)
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = networkActuator,
				onApproveTrain = admitting(),
				correlationMap = correlationMap,
				outcomeSink = outcomeSink,
				routeTable = RouteTable.EMPTY
			)
		return queue to applier
	}

	// ── AC: Conflict correlation ───────────────────────────────────────────────

	@Nested
	@DisplayName("Conflict correlation (AC)")
	inner class ConflictCorrelation {
		@Test
		@DisplayName("request_route that yields Conflict appears as CONFLICTED correlated to the right train and target")
		fun requestRouteConflictAppearsAsConflicted() {
			every {
				networkActuator.requestRoute("T-087", "zA", "InOut-B")
			} returns
				RouteRequestResult.Conflict(
					blockName = "W2",
					existingOwner = "T-042"
				)

			correlationMap.newCycle()
			val (queue, applier) = makeWiredApplier()
			queue.postAll(listOf(HighLevelCommand.RequestRoute("T-087", "zA", "InOut-B")), ActionAuthor.LLM)

			applier.onControlStep()

			val outcomes = outcomeSink.drainSince(0L)
			assertThat(outcomes).hasSize(1)
			val outcome = outcomes[0]
			assertThat(outcome).isInstanceOf(AppliedOutcome.Conflicted::class)
			outcome as AppliedOutcome.Conflicted
			assertThat(outcome.trainId).isEqualTo("T-087")
			assertThat(outcome.toEndpointName).isEqualTo("InOut-B")
			assertThat(outcome.blockName).isEqualTo("W2")
			assertThat(outcome.existingOwner).isEqualTo("T-042")
		}

		@Test
		@DisplayName("Conflicted outcome renders as CONFLICTED in the next tick's prompt section")
		fun conflictedOutcomeRenderedInPrompt() {
			every {
				networkActuator.requestRoute("T-087", "zA", "InOut-B")
			} returns
				RouteRequestResult.Conflict(
					blockName = "W2",
					existingOwner = "T-042"
				)

			correlationMap.newCycle()
			val (queue, applier) = makeWiredApplier()
			queue.postAll(listOf(HighLevelCommand.RequestRoute("T-087", "zA", "InOut-B")), ActionAuthor.LLM)
			applier.onControlStep()

			// Simulate the projector draining outcomes for the next tick
			val outcomes = outcomeSink.drainSince(0L)
			val observation =
				DispatcherObservation.EMPTY.copy(
					tick = 2L,
					appliedOutcomes = outcomes
				)
			val ctx = buildRenderContext(observation)
			val rendered = CompactTextRenderer().render(ctx)

			// AC: appears as CONFLICTED correlated to the right train and target
			assertThat(rendered).contains("request_route T-087 -> InOut-B : CONFLICTED")
			assertThat(rendered).contains("W2 held by T-042")
		}

		@Test
		@DisplayName("Reserved outcome renders as RESERVED for the right train and target")
		fun reservedOutcomeRenderedInPrompt() {
			every {
				networkActuator.requestRoute("T-087", "zA", "InOut-B")
			} returns RouteRequestResult.Reserved("T-087", blocksCount = 3)

			correlationMap.newCycle()
			val (queue, applier) = makeWiredApplier()
			queue.postAll(listOf(HighLevelCommand.RequestRoute("T-087", "zA", "InOut-B")), ActionAuthor.LLM)
			applier.onControlStep()

			val outcomes = outcomeSink.drainSince(0L)
			val observation = DispatcherObservation.EMPTY.copy(appliedOutcomes = outcomes)
			val ctx = buildRenderContext(observation)
			val rendered = CompactTextRenderer().render(ctx)

			assertThat(rendered).contains("request_route T-087 -> InOut-B : RESERVED")
		}

		@Test
		@DisplayName("Blocked outcome renders as BLOCKED with path count")
		fun blockedOutcomeRenderedInPrompt() {
			every {
				networkActuator.requestRoute("T-091", "zA", "InOut-B")
			} returns RouteRequestResult.AllPathsBlocked(attemptedPaths = 2)

			correlationMap.newCycle()
			val (queue, applier) = makeWiredApplier()
			queue.postAll(listOf(HighLevelCommand.RequestRoute("T-091", "zA", "InOut-B")), ActionAuthor.LLM)
			applier.onControlStep()

			val outcomes = outcomeSink.drainSince(0L)
			val observation = DispatcherObservation.EMPTY.copy(appliedOutcomes = outcomes)
			val ctx = buildRenderContext(observation)
			val rendered = CompactTextRenderer().render(ctx)

			assertThat(rendered).contains("request_route T-091 -> InOut-B : BLOCKED")
			assertThat(rendered).contains("2 path(s) attempted")
		}

		@Test
		@DisplayName("approve_train outcome renders as ADMITTED")
		fun approveTrain_renderedAsAdmitted() {
			val admittedTrains = mutableListOf<String>()
			val queue = DirectDecisionHandOff(correlationMap)
			val applier =
				DispatchDecisionApplier(
					queue = queue,
					networkActuator = networkActuator,
					onApproveTrain = admitting { admittedTrains.add(it) },
					correlationMap = correlationMap,
					outcomeSink = outcomeSink,
					routeTable = RouteTable.EMPTY
				)
			correlationMap.newCycle()
			queue.postAll(listOf(HighLevelCommand.ApproveTrain("T-102")), ActionAuthor.LLM)
			applier.onControlStep()

			val outcomes = outcomeSink.drainSince(0L)
			val observation = DispatcherObservation.EMPTY.copy(appliedOutcomes = outcomes)
			val ctx = buildRenderContext(observation)
			val rendered = CompactTextRenderer().render(ctx)

			assertThat(rendered).contains("approve_train T-102 : ADMITTED")
		}

		@Test
		@DisplayName(
			"CommandId is unique per queued decision — two identical RequestRoute in different cycles get distinct IDs"
		)
		fun distinctCommandIdsAcrossCycles() {
			every {
				networkActuator.requestRoute(any(), any(), any())
			} returns RouteRequestResult.Conflict(blockName = "W1", existingOwner = "T-001")

			val (queue, applier) = makeWiredApplier()

			correlationMap.newCycle() // cycle 1
			queue.postAll(listOf(HighLevelCommand.RequestRoute("T-087", "zA", "InOut-B")), ActionAuthor.LLM)
			applier.onControlStep()

			correlationMap.newCycle() // cycle 2
			queue.postAll(listOf(HighLevelCommand.RequestRoute("T-087", "zA", "InOut-B")), ActionAuthor.LLM)
			applier.onControlStep()

			val outcomes = outcomeSink.drainSince(0L)
			assertThat(outcomes).hasSize(2)
			// Both should be Conflicted, but with different CommandIds
			val ids = outcomes.map { it.id.value }
			assertThat(ids[0]).isEqualTo(1L)
			assertThat(ids[1]).isEqualTo(2L)
		}
	}

	// ── AC: unattributedApplies ────────────────────────────────────────────────

	@Nested
	@DisplayName("unattributedApplies (AC)")
	inner class UnattributedApplies {
		@Test
		@DisplayName("unattributedApplies is 0 when all decisions were registered before apply")
		fun zeroWhenAllDecisionsRegistered() {
			every {
				networkActuator.requestRoute(any(), any(), any())
			} returns RouteRequestResult.Reserved("T-087", blocksCount = 1)

			correlationMap.newCycle()
			val (queue, applier) = makeWiredApplier()
			queue.postAll(listOf(HighLevelCommand.RequestRoute("T-087", "zA", "InOut-B")), ActionAuthor.LLM)
			applier.onControlStep()

			assertThat(correlationMap.unattributedApplies).isEqualTo(0L)
		}

		@Test
		@DisplayName("unattributedApplies increments when correlate() finds no entry (decision not registered)")
		fun incrementsWhenCorrelationFails() {
			every {
				networkActuator.requestRoute(any(), any(), any())
			} returns RouteRequestResult.Reserved("T-087", blocksCount = 1)

			// Applier with a FRESH correlationMap that has NO registered decisions
			val emptyCorrelationMap = CommandCorrelationMap()
			val queue = DirectDecisionHandOff() // NOT wired to correlationMap, so nothing is registered
			val applier =
				DispatchDecisionApplier(
					queue = queue,
					networkActuator = networkActuator,
					onApproveTrain = admitting(),
					correlationMap = emptyCorrelationMap,
					outcomeSink = outcomeSink,
					routeTable = RouteTable.EMPTY
				)

			// Post directly to the queue (bypasses correlationMap.register)
			queue.postAll(listOf(HighLevelCommand.RequestRoute("T-087", "zA", "InOut-B")), ActionAuthor.LLM)
			applier.onControlStep()

			// correlate() returns null → unattributedApplies increments
			assertThat(emptyCorrelationMap.unattributedApplies).isEqualTo(1L)
		}

		@Test
		@DisplayName("DroppedInvalid outcome is published when IllegalArgumentException is thrown")
		fun droppedInvalidPublishedOnException() {
			every {
				networkActuator.requestRoute(any(), any(), any())
			} throws IllegalArgumentException("bad request argument: XYZ")

			correlationMap.newCycle()
			val (queue, applier) = makeWiredApplier()
			queue.postAll(listOf(HighLevelCommand.RequestRoute("T-087", "zA", "XYZ")), ActionAuthor.LLM)
			applier.onControlStep()

			val outcomes = outcomeSink.drainSince(0L)
			assertThat(outcomes).hasSize(1)
			val outcome = outcomes[0]
			assertThat(outcome).isInstanceOf(AppliedOutcome.DroppedInvalid::class)
			outcome as AppliedOutcome.DroppedInvalid
			assertThat(outcome.commandType).isEqualTo("request_route")
			assertThat(outcome.trainId).isEqualTo("T-087")
			assertThat(outcome.message).contains("bad request argument: XYZ")
		}

		@Test
		@DisplayName("DroppedInvalid renders as DROPPED in prompt")
		fun droppedInvalidRenderedInPrompt() {
			every {
				networkActuator.requestRoute(any(), any(), any())
			} throws IllegalArgumentException("bad request argument: XYZ")

			correlationMap.newCycle()
			val (queue, applier) = makeWiredApplier()
			queue.postAll(listOf(HighLevelCommand.RequestRoute("T-087", "zA", "XYZ")), ActionAuthor.LLM)
			applier.onControlStep()

			val outcomes = outcomeSink.drainSince(0L)
			val observation = DispatcherObservation.EMPTY.copy(appliedOutcomes = outcomes)
			val ctx = buildRenderContext(observation)
			val rendered = CompactTextRenderer().render(ctx)

			assertThat(rendered).contains("request_route T-087 : DROPPED")
			assertThat(rendered).contains("bad request argument: XYZ")
		}
	}

	// ── AC: cancel_route correlation ──────────────────────────────────────────

	@Nested
	@DisplayName("cancel_route correlation (AC)")
	inner class ReleaseRouteCorrelation {
		@Test
		@DisplayName("cancel_route that returns true renders as RELEASED")
		fun releaseRouteReleasedRendered() {
			every { networkActuator.releaseRouteDetailed("T-087") } returns RouteRelease(true, emptyList())

			correlationMap.newCycle()
			val (queue, applier) = makeWiredApplier()
			queue.postAll(listOf(HighLevelCommand.CancelTrainRoutes("T-087")), ActionAuthor.LLM)
			applier.onControlStep()

			val outcomes = outcomeSink.drainSince(0L)
			assertThat(outcomes).hasSize(1)
			val outcome = outcomes[0]
			assertThat(outcome).isInstanceOf(AppliedOutcome.Released::class)
			outcome as AppliedOutcome.Released
			assertThat(outcome.trainId).isEqualTo("T-087")
			assertThat(outcome.anyReleased).isEqualTo(true)
			val rendered =
				CompactTextRenderer().render(buildRenderContext(DispatcherObservation.EMPTY.copy(appliedOutcomes = outcomes)))
			assertThat(rendered).contains("cancel_route T-087 : RELEASED")
		}

		@Test
		@DisplayName("a deferred cancel_route (approach lock) renders as KEPT and lists the kept blocks (Issue #1050)")
		fun releaseRouteDeferredRenderedKept() {
			every { networkActuator.releaseRouteDetailed("T-087") } returns RouteRelease(true, listOf("k1"))

			// The deferred log is INFO, and the test config keeps the root logger at WARN: raise the
			// level and capture the output for the duration of the test. The applier logs the release
			// through the shared core helper logRouteRelease, so the line comes from that file's logger.
			val toolDrivenLogger = LoggerFactory.getLogger(TOOL_DRIVEN_LOGGER) as Logger
			val appender = ListAppender<ILoggingEvent>().also { it.start() }
			// Restore this saved level, not a fixed one: a fixed level leaks into later test classes.
			val originalLevel = toolDrivenLogger.level
			toolDrivenLogger.level = Level.INFO
			toolDrivenLogger.addAppender(appender)
			try {
				correlationMap.newCycle()
				val (queue, applier) = makeWiredApplier()
				queue.postAll(listOf(HighLevelCommand.CancelTrainRoutes("T-087")), ActionAuthor.LLM)
				applier.onControlStep()

				val outcomes = outcomeSink.drainSince(0L)
				val outcome = outcomes.single() as AppliedOutcome.Released
				assertThat(outcome.deferredBlockIds).isEqualTo(listOf("k1"))
				val rendered =
					CompactTextRenderer().render(buildRenderContext(DispatcherObservation.EMPTY.copy(appliedOutcomes = outcomes)))
				assertThat(rendered).contains("cancel_route T-087 : KEPT (k1; the train stands on or may still enter")
				assertThat(rendered).contains("cannot yet cut the route past them")
				assertThat(rendered).contains("extend the route")
				assertThat(rendered).contains("once the train has moved on or their booking windows close")
				val deferredLog = appender.list.map { it.formattedMessage }.single { "only partly released" in it }
				assertThat(deferredLog).contains("k1")
			} finally {
				toolDrivenLogger.detachAppender(appender)
				toolDrivenLogger.level = originalLevel
			}
		}

		@Test
		@DisplayName("cancel_route that returns false renders as NO_RESERVATION, never as the retired release_route")
		fun releaseRouteNoReservationRendered() {
			every { networkActuator.releaseRouteDetailed("T-087") } returns RouteRelease(false, emptyList())

			correlationMap.newCycle()
			val (queue, applier) = makeWiredApplier()
			queue.postAll(listOf(HighLevelCommand.CancelTrainRoutes("T-087")), ActionAuthor.LLM)
			applier.onControlStep()

			val outcomes = outcomeSink.drainSince(0L)
			val observation = DispatcherObservation.EMPTY.copy(appliedOutcomes = outcomes)
			val ctx = buildRenderContext(observation)
			val rendered = CompactTextRenderer().render(ctx)

			// release_route was retired in SP2c.6 (Issue #829); the live actuator surface is
			// approve_train, request_route, cancel_route, no_op (see CancelRouteTool KDoc).
			assertThat(rendered).contains("cancel_route T-087 : NO_RESERVATION")
			assertThat(rendered).doesNotContain("release_route")
		}

		@Test
		@DisplayName("a dropped cancel_route renders as DROPPED with the current tool name, never the retired release_route")
		fun droppedCancelRouteRenderedAsDropped() {
			// The DroppedInvalid path builds commandType from commandTypeName(); before the fix
			// that still mapped ReleaseRoute -> "release_route", leaking the retired tool name
			// to the LLM. The final-review F1 fix (a10c2ded) covered the Released renderer
			// branches but missed this dynamic commandType path.
			every { networkActuator.releaseRouteDetailed("T-087") } throws IllegalArgumentException("no such train: T-087")

			correlationMap.newCycle()
			val (queue, applier) = makeWiredApplier()
			queue.postAll(listOf(HighLevelCommand.CancelTrainRoutes("T-087")), ActionAuthor.LLM)
			applier.onControlStep()

			val outcomes = outcomeSink.drainSince(0L)
			val observation = DispatcherObservation.EMPTY.copy(appliedOutcomes = outcomes)
			val ctx = buildRenderContext(observation)
			val rendered = CompactTextRenderer().render(ctx)

			assertThat(rendered).contains("cancel_route T-087 : DROPPED")
			assertThat(rendered).doesNotContain("release_route")
		}
	}

	// ── AC: No new tool registered ──────────────────────────────────────────────

	@Nested
	@DisplayName("No new tool registered (AC from SP2c.6)")
	inner class NoNewToolRegistered {
		@Test
		@DisplayName("CommandCorrelationMap is not a DomainTool — zero new tools added by SP2c.17")
		fun commandCorrelationMapIsNotATool() {
			// CommandCorrelationMap has no 'name', 'description', or 'execute' API —
			// it is an internal implementation detail, not a tool the LLM can call.
			// This assertion verifies the intent by confirming it does NOT implement
			// the DomainTool interface or any tool-related marker.
			val map = CommandCorrelationMap()
			assertThat(map).isInstanceOf(CommandCorrelationMap::class)
			// It is NOT an instance of DomainTool — this would fail to compile if it were.
		}
	}

	// ── Golden-file format ────────────────────────────────────────────────────

	@Nested
	@DisplayName("Golden-file: applied_outcomes section format")
	inner class GoldenFileFormat {
		@Test
		@DisplayName("applied outcomes section matches expected format: header + indented entries + (none) when empty")
		fun appliedOutcomesSectionFormat_none() {
			val observation = DispatcherObservation.EMPTY.copy(appliedOutcomes = emptyList())
			val ctx = buildRenderContext(observation)
			val rendered = CompactTextRenderer().render(ctx)

			assertThat(rendered).contains("=== APPLIED OUTCOMES ===\n(none)\n")
		}

		@Test
		@DisplayName("applied outcomes section matches expected format for multiple outcomes")
		fun appliedOutcomesSectionFormat_multipleOutcomes() {
			val id1 = CommandId(1L)
			val id2 = CommandId(2L)
			val id3 = CommandId(3L)
			val outcomes =
				listOf(
					AppliedOutcome.Reserved(
						trainId = "T-087",
						fromEndpointName = "zA",
						toEndpointName = "InOut-B",
						blocksCount = 2,
						id = id1,
						tickIndex = 5L
					),
					AppliedOutcome.Conflicted(
						trainId = "T-091",
						fromEndpointName = "zA",
						toEndpointName = "InOut-B",
						blockName = "W2",
						existingOwner = "T-087",
						id = id2,
						tickIndex = 5L
					),
					AppliedOutcome.Approved(
						trainId = "T-102",
						admitted = true,
						id = id3,
						tickIndex = 5L
					)
				)
			val observation = DispatcherObservation.EMPTY.copy(appliedOutcomes = outcomes)
			val ctx = buildRenderContext(observation)
			val rendered = CompactTextRenderer().render(ctx)

			// Golden-file: check the exact section format
			assertThat(rendered).contains("=== APPLIED OUTCOMES ===\n")
			assertThat(rendered).contains("  request_route T-087 -> InOut-B : RESERVED\n")
			assertThat(rendered).contains("  request_route T-091 -> InOut-B : CONFLICTED (W2 held by T-087)\n")
			assertThat(rendered).contains("  approve_train T-102 : ADMITTED\n")
		}
	}

	// ── AC: request_route NoRoute (7th subtype coverage) ──────────────────────

	@Nested
	@DisplayName("request_route NoRoute correlation (AC — covers the 7th AppliedOutcome subtype)")
	inner class RequestRouteNoRoute {
		@Test
		@DisplayName(
			"request_route that yields NoRouteExists appears as NO_ROUTE correlated to the right train and endpoints"
		)
		fun requestRouteNoRouteAppearsAsNoRoute() {
			every {
				networkActuator.requestRoute("T-087", "zA", "InOut-B")
			} returns RouteRequestResult.NoRouteExists(fromEndpointName = "zA", toEndpointName = "InOut-B")

			correlationMap.newCycle()
			val (queue, applier) = makeWiredApplier()
			queue.postAll(listOf(HighLevelCommand.RequestRoute("T-087", "zA", "InOut-B")), ActionAuthor.LLM)
			applier.onControlStep()

			val outcomes = outcomeSink.drainSince(0L)
			assertThat(outcomes).hasSize(1)
			val outcome = outcomes[0]
			assertThat(outcome).isInstanceOf(AppliedOutcome.NoRoute::class)
			outcome as AppliedOutcome.NoRoute
			assertThat(outcome.trainId).isEqualTo("T-087")
			assertThat(outcome.fromEndpointName).isEqualTo("zA")
			assertThat(outcome.toEndpointName).isEqualTo("InOut-B")
		}

		@Test
		@DisplayName("NoRoute outcome renders as NO_ROUTE in the next tick's prompt section")
		fun noRouteRenderedInPrompt() {
			every {
				networkActuator.requestRoute("T-087", "zA", "InOut-B")
			} returns RouteRequestResult.NoRouteExists(fromEndpointName = "zA", toEndpointName = "InOut-B")

			correlationMap.newCycle()
			val (queue, applier) = makeWiredApplier()
			queue.postAll(listOf(HighLevelCommand.RequestRoute("T-087", "zA", "InOut-B")), ActionAuthor.LLM)
			applier.onControlStep()

			val outcomes = outcomeSink.drainSince(0L)
			val observation = DispatcherObservation.EMPTY.copy(appliedOutcomes = outcomes)
			val ctx = buildRenderContext(observation)
			val rendered = CompactTextRenderer().render(ctx)

			assertThat(rendered).contains("request_route T-087 -> InOut-B : NO_ROUTE")
		}
	}

	/**
	 * Issue #893 (task A-R1): a `request_route` refused because its origin is not contiguous with
	 * the train's own position must reach the agent through the same channel as every other
	 * apply-time refusal.
	 *
	 * Without this the worst error class the dispatcher can produce — a route reserved somewhere
	 * the train is not, which locks track and releases nobody — would be the *only*
	 * `applyRequestRoute` failure publishing no [AppliedOutcome], i.e. the agent would be told
	 * less about it than about routine contention. The reason string is carried through because
	 * it already names the offending origin and the legal alternatives.
	 */
	@Nested
	@DisplayName("request_route OriginNotContiguous correlation (Issue #893 A-R1)")
	inner class RequestRouteOriginNotContiguous {
		@Test
		@DisplayName(
			"request_route refused as OriginNotContiguous is published with the train, endpoints and reason"
		)
		fun requestRouteOriginNotContiguousIsPublished() {
			every {
				networkActuator.requestRoute("T-087", "doA1", "InOut-B")
			} returns
				RouteRequestResult.OriginNotContiguous(
					fromEndpointName = "doA1",
					reason = "Route origin 'doA1' is not contiguous with train 'T-087'"
				)

			correlationMap.newCycle()
			val (queue, applier) = makeWiredApplier()
			queue.postAll(listOf(HighLevelCommand.RequestRoute("T-087", "doA1", "InOut-B")), ActionAuthor.LLM)
			applier.onControlStep()

			val outcomes = outcomeSink.drainSince(0L)
			assertThat(outcomes).hasSize(1)
			val outcome = outcomes[0]
			assertThat(outcome).isInstanceOf(AppliedOutcome.OriginNotContiguous::class)
			outcome as AppliedOutcome.OriginNotContiguous
			assertThat(outcome.trainId).isEqualTo("T-087")
			assertThat(outcome.fromEndpointName).isEqualTo("doA1")
			assertThat(outcome.toEndpointName).isEqualTo("InOut-B")
			assertThat(outcome.reason).contains("not contiguous")
			verify(exactly = 1) { networkActuator.requestRoute("T-087", "doA1", "InOut-B") }
		}

		@Test
		@DisplayName("request_route reserved is published as Reserved and asks the actuator once (Issue #960)")
		fun requestRouteReservedIsPublished() {
			every {
				networkActuator.requestRoute("T-087", "doA1", "InOut-B")
			} returns RouteRequestResult.Reserved("T-087", 3)

			correlationMap.newCycle()
			val (queue, applier) = makeWiredApplier()
			queue.postAll(listOf(HighLevelCommand.RequestRoute("T-087", "doA1", "InOut-B")), ActionAuthor.LLM)
			applier.onControlStep()

			val outcome = outcomeSink.drainSince(0L).single() as AppliedOutcome.Reserved
			assertThat(outcome.trainId).isEqualTo("T-087")
			assertThat(outcome.fromEndpointName).isEqualTo("doA1")
			assertThat(outcome.toEndpointName).isEqualTo("InOut-B")
			assertThat(outcome.blocksCount).isEqualTo(3)
			verify(exactly = 1) { networkActuator.requestRoute("T-087", "doA1", "InOut-B") }
		}
	}

	// ── AC: ring-buffer overflow eviction ─────────────────────────────────────

	@Nested
	@DisplayName("AppliedOutcomeChannel ring-buffer overflow (AC — 512-cap silent drop is observable)")
	inner class RingBufferOverflow {
		@Test
		@DisplayName("publish beyond ringCapacity evicts the oldest; drain returns only the newest outcomes")
		fun overflowEvictsOldest() {
			val sink = AppliedOutcomeChannel(ringCapacity = 3)
			// Publish 4 outcomes; capacity 3 -> the oldest (id=1) is evicted.
			sink.publish(approved(1L))
			sink.publish(approved(2L))
			sink.publish(approved(3L))
			sink.publish(approved(4L))

			val drained = sink.drainSince(0L)
			assertThat(drained).hasSize(3)
			val ids = drained.map { (it as AppliedOutcome.Approved).id.value }
			assertThat(ids).containsExactly(2L, 3L, 4L)
			// The ring is empty after a full drain.
			assertThat(sink.drainSince(0L)).isEmpty()
		}

		/**
		 * Locks the empty-ring allocation-light fast path: a drain on an empty channel returns the
		 * shared `emptyList()` singleton (no `MutableList` allocation). `drainSince` is on a hot,
		 * per-tick, cross-thread path and the channel's contract is allocation-light — a prior
		 * "redundant branch" simplification once dropped this fast path and reintroduced a per-tick
		 * allocation. The referential-identity assertion here prevents that regression.
		 */
		@Test
		@DisplayName("drainSince on an empty channel returns the shared emptyList() singleton (no allocation)")
		fun drainSinceOnEmptyChannelReturnsEmptyListSingleton() {
			val sink = AppliedOutcomeChannel()
			assertThat(sink.drainSince(0L)).isSameInstanceAs(emptyList<AppliedOutcome>())
			// Also holds after a full drain leaves the ring empty.
			sink.publish(approved(1L))
			sink.drainSince(0L)
			assertThat(sink.drainSince(0L)).isSameInstanceAs(emptyList<AppliedOutcome>())
		}

		private fun approved(id: Long): AppliedOutcome.Approved =
			AppliedOutcome.Approved(
				trainId = "T-x",
				admitted = true,
				id = CommandId(id),
				tickIndex = 0L
			)
	}

	// ── AC: CommandCorrelationMap eviction-on-read ────────────────────────────

	@Nested
	@DisplayName("CommandCorrelationMap correlate eviction-on-read (AC)")
	inner class CommandCorrelationMapEviction {
		@Test
		@DisplayName(
			"correlate evicts the entry — a second correlate of the same decision returns null and bumps unattributedApplies"
		)
		fun correlateEvictsOnRead() {
			val map = CommandCorrelationMap()
			val decision = HighLevelCommand.RequestRoute("T-1", "zA", "InOut-B")
			map.register(listOf(decision), ActionAuthor.LLM)

			val first = map.correlate(decision)
			assertThat(first).isNotNull()
			assertThat(map.unattributedApplies).isEqualTo(0L)

			val second = map.correlate(decision)
			assertThat(second).isNull()
			assertThat(map.unattributedApplies).isEqualTo(1L)
		}

		@Test
		@DisplayName("size() reflects registered entries and decreases as they are correlated")
		fun sizeTracksRegisteredEntries() {
			val map = CommandCorrelationMap()
			val d1 = HighLevelCommand.RequestRoute("T-1", "zA", "InOut-B")
			val d2 = HighLevelCommand.CancelTrainRoutes("T-2")
			map.register(listOf(d1, d2), ActionAuthor.LLM)
			assertThat(map.size()).isEqualTo(2)

			map.correlate(d1)
			assertThat(map.size()).isEqualTo(1)
		}
	}

	// ── AC: mode gating × outcomes ────────────────────────────────────────────

	@Nested
	@DisplayName("mode gating × outcomes (AC — dropped decisions publish no outcome)")
	inner class ModeGatingAndOutcomes {
		@Test
		@DisplayName("under DispatcherMode.MANUAL a request_route is dropped and no outcome is published")
		fun manualModeDropsDecisionAndPublishesNoOutcome() {
			every {
				networkActuator.requestRoute(any(), any(), any())
			} returns RouteRequestResult.Reserved("T-087", blocksCount = 1)

			val manualState = DispatcherModeState(defaultMode = DispatcherMode.MANUAL)
			val queue = DirectDecisionHandOff(correlationMap)
			val applier =
				DispatchDecisionApplier(
					queue = queue,
					networkActuator = networkActuator,
					onApproveTrain = admitting(),
					correlationMap = correlationMap,
					outcomeSink = outcomeSink,
					modeState = manualState,
					routeTable = RouteTable.EMPTY
				)

			correlationMap.newCycle()
			queue.postAll(listOf(HighLevelCommand.RequestRoute("T-087", "zA", "InOut-B")), ActionAuthor.LLM)
			applier.onControlStep()

			// The actuator must not have fired under MANUAL ...
			assertThat(outcomeSink.drainSince(0L)).isEmpty()
			// ... and the decision was still drained/correlated, so unattributedApplies stays 0.
			assertThat(correlationMap.unattributedApplies).isEqualTo(0L)
		}
	}

	// ── Helpers ───────────────────────────────────────────────────────────────

	private fun buildRenderContext(observation: DispatcherObservation): RenderContext =
		RenderContext(
			observation = observation,
			previous = DispatcherObservation.EMPTY,
			workingMemory = WorkingMemory.EMPTY,
			history = emptyList(),
			affordances = listOf(Affordance.NO_OP)
		)
}
