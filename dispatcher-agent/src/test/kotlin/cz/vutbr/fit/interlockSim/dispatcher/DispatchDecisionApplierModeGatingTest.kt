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
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.command.SemiAutoRowState
import cz.vutbr.fit.interlockSim.ports.AdmissionOutcome
import cz.vutbr.fit.interlockSim.ports.HoldOutcome
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.TrainLifecyclePort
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
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * SP2b.4 (Issue #559) tests for [DispatchDecisionApplier] mode gating.
 *
 * Verifies that when a [DispatcherModeState] is wired the applier honours the
 * effective [DispatcherMode]:
 * - [DispatcherMode.AUTO] — apply directly, matching pre-SP2b.4 behaviour.
 * - [DispatcherMode.SEMI_AUTO] — call the approver; apply on `true`, drop on `false`;
 *   drop with a warning when no approver is wired.
 * - [DispatcherMode.MANUAL] — drop every actuating decision;
 *   [HighLevelCommand.NoOp()] still flows through as a no-op.
 * - Mode changes take effect immediately for the next drained decision.
 *
 * @since Issue #559 (SP2b.4 — Goal 10)
 */
@DisplayName("DispatchDecisionApplier — SP2b.4 DispatcherMode gating (Issue #559)")
@Timeout(10, unit = TimeUnit.SECONDS)
class DispatchDecisionApplierModeGatingTest {
	private lateinit var networkActuator: NetworkActuatorPort
	private lateinit var trainLifecyclePort: TrainLifecyclePort
	private val approvedTrains = mutableListOf<String>()
	private val onApproveTrain: (String) -> AdmissionOutcome = admitting { approvedTrains.add(it) }

	@BeforeEach
	fun setUp() {
		networkActuator = mockk(relaxed = true)
		trainLifecyclePort = mockk(relaxed = true)
		every { networkActuator.requestRoute(any(), any(), any()) } returns RouteRequestResult.Reserved("T1", 1)
		every { trainLifecyclePort.hold(any(), any()) } returns HoldOutcome.Accepted
		approvedTrains.clear()
	}

	private fun makeApplier(
		modeState: DispatcherModeState?,
		semiAutoRows: SemiAutoRowHolder? = null,
		rejections: MutableList<OperatorRejection> = mutableListOf(),
		admission: (String) -> AdmissionOutcome = onApproveTrain
	): Pair<DirectDecisionHandOff, DispatchDecisionApplier> {
		val queue = DirectDecisionHandOff()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = networkActuator,
				onApproveTrain = admission,
				trainLifecyclePort = trainLifecyclePort,
				modeState = modeState,
				semiAutoRows = semiAutoRows,
				operatorRejectionSink = { rejections += it },
				routeTable = HoldCommandFixture.routeTable(),
				snapshotSource = { HoldCommandFixture.snapshot("T1") }
			)
		return queue to applier
	}

	/**
	 * The hold of T1 (Issue #1483): no decision any more, but the `hold_train` command, which the applier
	 * translates into the low-level `Hold` that reaches [TrainLifecyclePort.hold].
	 */
	private fun DispatchDecisionApplier.holdT1() =
		applyCommands(listOf(HoldCommandFixture.command("T1")), ActionAuthor.LLM, "", 1L)

	// ── Default behaviour: no mode state → apply everything ───────────────────

	@Test
	@DisplayName("With no modeState wired, every decision is applied (backward compatibility)")
	fun noModeState_appliesEverything() {
		val (queue, applier) = makeApplier(modeState = null)
		queue.postAll(
			listOf(
				HighLevelCommand.ApproveTrain("T1"),
				HighLevelCommand.ReservePath("T1", "zA", "doA1"),
				HighLevelCommand.NoOp()
			),
			ActionAuthor.LLM
		)

		applier.onControlStep()
		applier.holdT1()

		assertThat(approvedTrains).containsExactly("T1")
		verify(exactly = 1) { networkActuator.requestRoute("T1", "zA", "doA1") }
		verify(exactly = 1) { trainLifecyclePort.hold("T1", HoldCommandFixture.release) }
	}

	// ── AUTO mode: apply everything ───────────────────────────────────────────

	@Nested
	@DisplayName("AUTO mode")
	inner class AutoMode {
		@Test
		@DisplayName("AUTO applies all decisions like pre-SP2b.4 behaviour")
		fun auto_appliesAll() {
			val state = DispatcherModeState() // defaults to AUTO
			val (queue, applier) = makeApplier(modeState = state)
			queue.postAll(
				listOf(
					HighLevelCommand.ApproveTrain("T1"),
					HighLevelCommand.ReservePath("T1", "zA", "doA1")
				),
				ActionAuthor.LLM
			)

			applier.onControlStep()
			applier.holdT1()

			assertThat(approvedTrains).containsExactly("T1")
			verify(exactly = 1) { networkActuator.requestRoute("T1", "zA", "doA1") }
			verify(exactly = 1) { trainLifecyclePort.hold("T1", HoldCommandFixture.release) }
		}

		@Test
		@DisplayName("AUTO still allows NoAction through as a no-op")
		fun auto_allowsNoAction() {
			val state = DispatcherModeState() // defaults to AUTO
			val (queue, applier) = makeApplier(modeState = state)
			queue.postAll(listOf(HighLevelCommand.NoOp()), ActionAuthor.LLM)

			// Must not throw and must not touch any actuator — NoAction is a no-op
			// regardless of mode and bypasses the mode gate in all three modes.
			applier.onControlStep()

			assertThat(approvedTrains).isEmpty()
			verify(exactly = 0) { networkActuator.requestRoute(any(), any(), any()) }
			verify(exactly = 0) { trainLifecyclePort.hold(any(), any()) }
		}
	}

	// ── MANUAL mode: drop everything except NoAction ─────────────────────────

	@Nested
	@DisplayName("MANUAL mode")
	inner class ManualMode {
		@Test
		@DisplayName("MANUAL drops ApproveTrain")
		fun manual_dropsApproveTrain() {
			val state = DispatcherModeState().apply { setOverride(DispatcherMode.MANUAL) }
			val (queue, applier) = makeApplier(modeState = state)
			queue.postAll(listOf(HighLevelCommand.ApproveTrain("T1")), ActionAuthor.LLM)

			applier.onControlStep()

			assertThat(approvedTrains).isEmpty()
		}

		@Test
		@DisplayName("MANUAL drops ReservePath (no actuator port call)")
		fun manual_dropsReservePath() {
			val state = DispatcherModeState().apply { setOverride(DispatcherMode.MANUAL) }
			val (queue, applier) = makeApplier(modeState = state)
			queue.postAll(listOf(HighLevelCommand.ReservePath("T1", "zA", "doA1")), ActionAuthor.LLM)

			applier.onControlStep()

			verify(exactly = 0) { networkActuator.requestRoute(any(), any(), any()) }
		}

		@Test
		@DisplayName("MANUAL drops a hold (no train-lifecycle port call)")
		fun manual_dropsHoldTrain() {
			val state = DispatcherModeState().apply { setOverride(DispatcherMode.MANUAL) }
			val (_, applier) = makeApplier(modeState = state)
			applier.holdT1()

			verify(exactly = 0) { trainLifecyclePort.hold(any(), any()) }
		}

		@Test
		@DisplayName("MANUAL still allows NoAction through as a no-op")
		fun manual_allowsNoAction() {
			val state = DispatcherModeState().apply { setOverride(DispatcherMode.MANUAL) }
			val (queue, applier) = makeApplier(modeState = state)
			queue.postAll(listOf(HighLevelCommand.NoOp()), ActionAuthor.LLM)

			// Must not throw and must not touch any actuator.
			applier.onControlStep()

			assertThat(approvedTrains).isEmpty()
			verify(exactly = 0) { networkActuator.requestRoute(any(), any(), any()) }
			verify(exactly = 0) { trainLifecyclePort.hold(any(), any()) }
		}
	}

	// ── SEMI_AUTO mode: a non-modal row (Issue #1619; converted from the blocking approver) ──

	@Nested
	@DisplayName("SEMI_AUTO mode")
	inner class SemiAutoMode {
		private val state = DispatcherModeState().apply { setOverride(DispatcherMode.SEMI_AUTO) }
		private val rows = SemiAutoRowHolder()

		private fun postTwo(queue: DirectDecisionHandOff) =
			queue.postAll(
				listOf(
					HighLevelCommand.ApproveTrain("T1"),
					HighLevelCommand.ReservePath("T1", "zA", "doA1")
				),
				ActionAuthor.LLM
			)

		@Test
		@DisplayName("SEMI_AUTO holds each decision as a row and applies nothing until approval")
		fun semiAuto_holdsRows() {
			val (queue, applier) = makeApplier(modeState = state, semiAutoRows = rows)
			postTwo(queue)

			applier.onControlStep()

			assertThat(rows.views().map { it.state })
				.containsExactly(SemiAutoRowState.WAITING, SemiAutoRowState.WAITING)
			assertThat(approvedTrains).isEmpty()
			verify(exactly = 0) { networkActuator.requestRoute(any(), any(), any()) }
		}

		@Test
		@DisplayName("SEMI_AUTO rows the operator approved commit at the next drain")
		fun semiAuto_approvedRowsCommit() {
			val (queue, applier) = makeApplier(modeState = state, semiAutoRows = rows)
			postTwo(queue)
			applier.onControlStep()
			rows.views().forEach { rows.approve(it.id) }

			applier.onControlStep()

			assertThat(approvedTrains).containsExactly("T1")
			verify(exactly = 1) { networkActuator.requestRoute("T1", "zA", "doA1") }
			assertThat(rows.views().map { it.state })
				.containsExactly(SemiAutoRowState.COMMITTED, SemiAutoRowState.COMMITTED)
		}

		@Test
		@DisplayName("SEMI_AUTO shows an approved row whose train is admitted already as refused, not committed (#1923)")
		fun semiAuto_uselessApprovalRowIsRefused() {
			val (queue, applier) =
				makeApplier(state, semiAutoRows = rows, admission = { AdmissionOutcome.Refused.ALREADY_ADMITTED })
			queue.postAll(listOf(HighLevelCommand.ApproveTrain("T1")), ActionAuthor.LLM)
			applier.onControlStep()
			rows.approve(rows.views().single().id)

			applier.onControlStep()

			val row = rows.views().single()
			assertThat(row.state).isEqualTo(SemiAutoRowState.REFUSED)
			assertThat(row.outcome).isEqualTo(SemiAutoRowHolder.refusedOutcome("APPROVE_REJECTED"))
		}

		@Test
		@DisplayName("SEMI_AUTO rows the operator rejected are never applied and reach the rejection sink")
		fun semiAuto_rejectedRowsDrop() {
			val rejections = mutableListOf<OperatorRejection>()
			val (queue, applier) = makeApplier(modeState = state, semiAutoRows = rows, rejections = rejections)
			postTwo(queue)
			applier.onControlStep()
			rows.views().forEach { rows.reject(it.id) }

			applier.onControlStep()

			assertThat(approvedTrains).isEmpty()
			verify(exactly = 0) { networkActuator.requestRoute(any(), any(), any()) }
			assertThat(rejections.map { it.trainId }).containsExactly("T1", "T1")
		}

		@Test
		@DisplayName("SEMI_AUTO rows keep the decisions' order and name them in words")
		fun semiAuto_rowsInOrder() {
			val (queue, applier) = makeApplier(modeState = state, semiAutoRows = rows)
			postTwo(queue)

			applier.onControlStep()

			assertThat(rows.views().map { it.summary })
				.containsExactly("admit train T1", "route for T1 from zA to doA1")
		}

		@Test
		@DisplayName("SEMI_AUTO with no row holder wired drops actuating decisions")
		fun semiAuto_noHolder_drops() {
			val (queue, applier) = makeApplier(modeState = state, semiAutoRows = null)
			postTwo(queue)

			applier.onControlStep()

			assertThat(approvedTrains).isEmpty()
			verify(exactly = 0) { networkActuator.requestRoute(any(), any(), any()) }
		}

		@Test
		@DisplayName("SEMI_AUTO holds no row for NoAction (bypass)")
		fun semiAuto_noAction_holdsNoRow() {
			val (queue, applier) = makeApplier(modeState = state, semiAutoRows = rows)
			queue.postAll(listOf(HighLevelCommand.NoOp()), ActionAuthor.LLM)

			applier.onControlStep()

			assertThat(approvedTrains).isEmpty()
			assertThat(rows.views()).isEmpty()
		}
	}

	// ── Mode transitions ──────────────────────────────────────────────────────

	@Nested
	@DisplayName("Mode transitions")
	inner class ModeTransitions {
		@Test
		@DisplayName("Switching from AUTO to MANUAL takes effect on the next drained decision")
		fun autoToManual_appliesToNextDecision() {
			val state = DispatcherModeState()
			val (queue, applier) = makeApplier(modeState = state)

			queue.postAll(listOf(HighLevelCommand.ApproveTrain("T1")), ActionAuthor.LLM)
			applier.onControlStep()
			assertThat(approvedTrains).containsExactly("T1")

			state.setOverride(DispatcherMode.MANUAL)
			queue.postAll(listOf(HighLevelCommand.ApproveTrain("T2")), ActionAuthor.LLM)
			applier.onControlStep()

			// T2 must be dropped; approved list still contains only T1.
			assertThat(approvedTrains).containsExactly("T1")
		}

		@Test
		@DisplayName("Clearing an override returns to AUTO and reapplies decisions")
		fun clearOverride_returnsToAuto() {
			val state = DispatcherModeState().apply { setOverride(DispatcherMode.MANUAL) }
			val (queue, applier) = makeApplier(modeState = state)

			queue.postAll(listOf(HighLevelCommand.ApproveTrain("T1")), ActionAuthor.LLM)
			applier.onControlStep()
			assertThat(approvedTrains).isEmpty()

			state.clearOverride()
			queue.postAll(listOf(HighLevelCommand.ApproveTrain("T2")), ActionAuthor.LLM)
			applier.onControlStep()
			assertThat(approvedTrains).containsExactly("T2")
		}
	}
}
