/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.command.SemiAutoRowState
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.OperatorRejection
import cz.vutbr.fit.interlockSim.dispatcher.SemiAutoRowDrain
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.testutil.OperatorRowEvents
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The SEMI_AUTO row of the routed LLM arm (Issue #1619, rulings F1, F3, F4): the routing thread holds a SEMI_AUTO
 * parent translated, at post time; the drain after the operator's approval commits it with author `OPERATOR`, V2
 * commands included; a row past K is refused `STALE_SNAPSHOT` with author `OPERATOR` through the existing refusal
 * reporting; a reject takes the parent out of the ledger and publishes nothing but one [OperatorRejection].
 */
@DisplayName(
	"A routed SEMI_AUTO row commits after approval, goes stale past K, and a reject is no refusal (Issue #1619)"
)
@Timeout(20, unit = TimeUnit.SECONDS)
class SemiAutoRoutedRowTest {
	private var tick = 1L
	private val rows = SemiAutoRowHolder()
	private val mode = DispatcherModeState(DispatcherMode.SEMI_AUTO)
	private val pipeline =
		RoutedPipeline(
			snapshotSource = { DispatchLoopSnapshot.EMPTY.copy(tick = tick) },
			routeTable = RouteTable.EMPTY,
			semiAutoRows = rows,
			modeState = mode
		)
	private val admitted = mutableListOf<String>()
	private val outcomes = mutableListOf<ActionOutcome>()
	private val events = OperatorRowEvents()

	private val actuator =
		mockk<NetworkActuatorPort>(relaxed = true) {
			every { releaseRouteById(any()) } returns RouteRelease(anyReleased = true, deferredBlockIds = emptyList())
		}
	private val applier =
		DispatchDecisionApplier(
			queue = DirectDecisionHandOff(),
			networkActuator = actuator,
			onApproveTrain = admitting { admitted += it },
			modeState = mode,
			semiAutoRows = rows,
			operatorRejectionSink = events,
			actionOutcomeSink = { outcomes += it },
			snapshotSource = { DispatchLoopSnapshot.EMPTY.copy(tick = tick) },
			routed = pipeline,
			routeTable = RouteTable.EMPTY
		)
	private var ids = 0L

	private fun parent(decision: HighLevelCommand) =
		RoutedDecision(decision, CommandCorrelationMap.CommandAndTick(CommandId(++ids), 0L, ActionAuthor.LLM))

	/** What the routing thread does under SEMI_AUTO: registers the parent's commands and holds them as one row. */
	private fun hold(
		parent: RoutedDecision,
		vararg commands: LowLevelCommand
	): Long = holdInCycle(1L, parent, *commands)

	private fun holdInCycle(
		cycleId: Long,
		parent: RoutedDecision,
		vararg commands: LowLevelCommand
	): Long {
		commands.forEach { pipeline.ledger.register(it, parent) }
		return rows.hold(LowLevelBatch(cycleId, tick, tick, commands.toList()), "row", routed = true).id
	}

	private fun step() {
		tick++
		applier.onControlStep()
	}

	@Test
	fun `an approved V1 row commits at the next drain with author OPERATOR`() {
		val id = hold(parent(HighLevelCommand.ApproveTrain("T1")), LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L))
		step()
		assertThat(admitted, name = "nothing before approval").isEmpty()
		rows.approve(id)

		step()

		assertThat(admitted).containsExactly("T1")
		assertThat(outcomes.single().authored.author).isEqualTo(ActionAuthor.OPERATOR)
		assertThat(pipeline.stamps.stamps().map { it.result }).containsExactly(CommitResult.Admitted)
		assertThat(rows.views().single().state).isEqualTo(SemiAutoRowState.COMMITTED)
		assertThat(events.taken, name = "one taken event for the committed row").containsExactly(true)
		assertThat(events.stale, name = "a committed-in-time row has no stale refusal").isEmpty()
	}

	@Test
	fun `an approved V2 row passes the command gate in SEMI_AUTO and commits`() {
		val v2 =
			RoutedDecision(
				HighLevelCommand.CancelRoute("R7"),
				CommandCorrelationMap.CommandAndTick(CommandId(++ids), 0L, ActionAuthor.LLM)
			)
		val id = hold(v2, LowLevelCommand.ReleaseRoute("R7", ActionAuthor.LLM, 0L))
		rows.approve(id)

		step()

		verify(exactly = 1) { actuator.releaseRouteById("R7") }
		assertThat(rows.views().single().state).isEqualTo(SemiAutoRowState.COMMITTED)
	}

	@Test
	fun `a row past K is refused STALE_SNAPSHOT with author OPERATOR and never committed`() {
		hold(parent(HighLevelCommand.ApproveTrain("T1")), LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L))

		repeat(4) { step() }

		assertThat(admitted).isEmpty()
		val stale = outcomes.single()
		assertThat(stale.denial?.code).isEqualTo(DenialCode.STALE_SNAPSHOT)
		assertThat(stale.authored.author).isEqualTo(ActionAuthor.OPERATOR)
		assertThat(rows.views().single().state).isEqualTo(SemiAutoRowState.STALE)
	}

	@Test
	fun `a rejected parent of two parts leaves the ledger, reaches the sink once and publishes nothing else`() {
		val parent = parent(HighLevelCommand.ApproveTrain("T1"))
		val id =
			hold(
				parent,
				LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L),
				LowLevelCommand.AdmitTrain("T2", ActionAuthor.LLM, 0L)
			)
		rows.reject(id)

		step()

		assertThat(events.rejected.map { it.trainId }).containsExactly("T1")
		assertThat(pipeline.ledger.partsOf(parent)).isEqualTo(0)
		assertThat(pipeline.ledger.pendingCommands()).isEqualTo(0)
		assertThat(outcomes, name = "no action outcome").isEmpty()
		assertThat(pipeline.stamps.stamps(), name = "no stamp").isEmpty()
		assertThat(admitted).isEmpty()
		// A rejected row produces neither row event: it leaves the holder without being taken or settled.
		assertThat(events.taken, name = "no taken event").isEmpty()
		assertThat(events.stale, name = "no stale event").isEmpty()
	}

	@Test
	fun `the routed drain counts an approved row taken past K once, with its approved stale refusal`() {
		val id =
			hold(
				parent(HighLevelCommand.ApproveTrain("T1")),
				LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L),
				LowLevelCommand.AdmitTrain("T2", ActionAuthor.LLM, 0L)
			)
		step()
		step()
		rows.approve(id)

		step()

		// Two commands, one row: the taken event counts the row, not the commands.
		assertThat(events.taken, name = "one taken event for the row").containsExactly(true)
		assertThat(events.stale, name = "the stale refusal of the approved row").containsExactly(true)
		assertThat(rows.views().single().state).isEqualTo(SemiAutoRowState.STALE)
	}

	@Test
	fun `the routed drain counts a row taken past K without an approval as an expiry`() {
		hold(parent(HighLevelCommand.ApproveTrain("T1")), LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L))

		repeat(4) { step() }

		assertThat(events.taken, name = "expired row taken").containsExactly(false)
		assertThat(events.stale, name = "expired stale refusal").containsExactly(false)
		assertThat(rows.views().single().state).isEqualTo(SemiAutoRowState.STALE)
	}

	@Test
	fun `the routing thread holds a SEMI_AUTO parent as a row instead of posting it`() {
		val run = pipeline.start()
		try {
			pipeline.handOff.handOverCycle(tick, listOf(HighLevelCommand.ApproveTrain("T1")), ActionAuthor.LLM, "")
			val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
			while (rows.views().isEmpty() && System.nanoTime() < deadline) Thread.sleep(5)

			assertThat(rows.views().map { it.summary }).containsExactly("admit train T1")
			assertThat(run.queue.pendingBatches(), name = "nothing in the queue").isEqualTo(0)
		} finally {
			pipeline.close()
		}
	}

	@Test
	fun `a row still held when the run ends counts as an undrained cycle`() {
		hold(parent(HighLevelCommand.ApproveTrain("T1")), LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L))

		pipeline.endRun()

		assertThat(pipeline.current.undrainedCycles()).isEqualTo(1L)
		assertThat(rows.views().single().state, name = "settled at the run end").isEqualTo(SemiAutoRowState.RUN_ENDED)
	}

	@Test
	fun `an approved row taken after its run closed is settled run ended, never left posted`() {
		val id = hold(parent(HighLevelCommand.ApproveTrain("T1")), LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L))
		rows.approve(id)
		pipeline.current.markClosed()

		step()

		val view = rows.views().single()
		assertThat(view.state).isEqualTo(SemiAutoRowState.RUN_ENDED)
		assertThat(view.outcome).isEqualTo(SemiAutoRowHolder.OUTCOME_RUN_ENDED)
		assertThat(admitted).isEmpty()
	}

	@Test
	fun `a cycle with both a queued batch and a held row is one undrained cycle, another cycle is a second`() {
		pipeline.queue.post(LowLevelBatch(1L, tick, tick, listOf(LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L))))
		holdInCycle(1L, parent(HighLevelCommand.ApproveTrain("T2")), LowLevelCommand.AdmitTrain("T2", ActionAuthor.LLM, 0L))
		assertThat(pipeline.current.undrainedCycles(), name = "one cycle").isEqualTo(1L)

		holdInCycle(2L, parent(HighLevelCommand.ApproveTrain("T3")), LowLevelCommand.AdmitTrain("T3", ActionAuthor.LLM, 0L))
		assertThat(pipeline.current.undrainedCycles(), name = "two cycles").isEqualTo(2L)
	}

	@Test
	fun `an inline row has no routing cycle and is never counted undrained`() {
		rows.hold(LowLevelBatch(1L, tick, tick, listOf(LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L))), "row")

		assertThat(pipeline.current.undrainedCycles()).isEqualTo(0L)
	}

	@Test
	fun `a posted row no command of which was carried out is never settled COMMITTED`() {
		val drain = SemiAutoRowDrain(rows, rejectionSink = null)
		val id =
			hold(
				parent(HighLevelCommand.ApproveTrain("T1")),
				LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L),
				LowLevelCommand.AdmitTrain("T2", ActionAuthor.LLM, 0L)
			)
		rows.approve(id)
		drain.drainAt(tick, pipeline.current, mockk())
		// The executor threw inside the routed drain: no commit was noted for the row before its settle.

		drain.settleRouted()

		val view = rows.views().single()
		assertThat(view.state).isEqualTo(SemiAutoRowState.REFUSED)
		assertThat(view.outcome).isEqualTo(SemiAutoRowHolder.OUTCOME_NOT_CARRIED)
	}
}
