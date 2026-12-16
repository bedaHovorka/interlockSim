/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.CorrelationCycleCounter
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.testutil.semaphoreCandidates
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * Unit tests for [KoogAgentPlanAdapter] (SP2b.9, Issue #566).
 *
 * ## SP2c.8 (Issue #831) — admission safety net deleted
 *
 * The admission safety net (`maybeForceAdmission`) has been deleted. These tests verify the
 * P3 principle: no non-LLM component originates a [DispatchDecision.ApproveTrain] during an
 * LLM run. With a no-op LLM (acting via tools but emitting no decisions), zero admission
 * decisions are force-posted to the command queue.
 *
 * @since Issue #566 (SP2b.9 — Goal 10); SP2c.6 (#829) simplifies the empty-decisions branch;
 *   SP2c.8 (#831) deletes the admission safety net
 */
class KoogAgentPlanAdapterTest {
	private val observation =
		DispatchObservation(
			snapshot = SimulationSnapshot.EMPTY,
			unapprovedTrains = emptyList(),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)

	private fun observationAt(simTime: Double): DispatchObservation =
		DispatchObservation(
			snapshot = SimulationSnapshot.EMPTY.copy(simTime = simTime),
			unapprovedTrains = emptyList(),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)

	private fun observationWithQueue(
		unapprovedTrains: List<QueuedTrainObservation>,
		approvedTrainCount: Int
	): DispatchObservation =
		DispatchObservation(
			snapshot =
				SimulationSnapshot.EMPTY.copy(
					trainPositions =
						List(approvedTrainCount) { index ->
							trainPosition(trainId = "active-$index", velocity = 0.0)
						}
				),
			unapprovedTrains = unapprovedTrains,
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)

	/**
	 * Builds an observation with one train per entry of [trains] (id to velocity), each carrying a
	 * `TrainPerceptionReading` unless it is listed in [withoutPerception]. A train has a path ahead
	 * (a `signalAheadName`) unless it is listed in [withoutSignalAhead].
	 */
	private fun observationWithPerceptions(
		trains: Map<String, Double>,
		withoutPerception: Set<String> = emptySet(),
		withoutSignalAhead: Set<String> = emptySet(),
		unapprovedTrains: List<QueuedTrainObservation> = emptyList(),
		innerBlockInputs: List<BlockInputObservation> = emptyList(),
		outerBlockInputs: List<BlockInputObservation> = emptyList()
	): DispatchObservation =
		DispatchObservation(
			snapshot =
				SimulationSnapshot.EMPTY.copy(
					trainPositions = trains.map { (id, velocity) -> trainPosition(id, velocity) },
					trainPerceptions =
						trains
							.filterKeys { it !in withoutPerception }
							.map { (id, velocity) ->
								trainPerception(
									trainId = id,
									velocity = velocity,
									signalAheadName = if (id in withoutSignalAhead) null else "S-$id"
								)
							}
				),
			unapprovedTrains = unapprovedTrains,
			innerBlockInputs = innerBlockInputs,
			outerBlockInputs = outerBlockInputs
		)

	/** Runs one silent cycle on [observation]; returns its tick record. */
	private fun silentCycleRecord(
		observation: DispatchObservation,
		result: (List<DispatchDecision>) -> Unit = {}
	): TickRecord {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } returns emptyList()
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		result(runBlocking { planAdapter.plan(observation) })

		assertThat(recorded).hasSize(1)
		return recorded.first()
	}

	/** Runs one silent cycle on [observation]; returns the outcome. */
	private fun silentCycleOutcome(observation: DispatchObservation): TickOutcome = silentCycleRecord(observation).outcome

	/**
	 * Issue #1413: with no rule fallback, a silent answer on a station that is not idle ends the cycle with no tool
	 * call, `TIMEOUT_NOOP` with `NO_TOOL_CALL` (Issue #1635; never a success, never `LLM_SILENT_NONACTIONABLE`), and
	 * nothing acts.
	 */
	private fun assertNoToolCallCycle(record: TickRecord) {
		assertThat(record.outcome).isEqualTo(TickOutcome.TIMEOUT_NOOP)
		assertThat(record.timeoutNoOpCause).isEqualTo(TimeoutNoOpCause.NO_TOOL_CALL)
	}

	@Test
	fun `silent cycle with every train moving and a path ahead reports LLM_SILENT_ALL_MOVING`() {
		var returned: List<DispatchDecision>? = null

		val record = silentCycleRecord(observationWithPerceptions(mapOf("t1" to 5.0, "t2" to 3.0))) { returned = it }

		assertThat(record.outcome).isEqualTo(TickOutcome.LLM_SILENT_ALL_MOVING)
		assertThat(returned).isNotNull().isEmpty()
	}

	private fun blockInput(
		state: TrackFacility.State = TrackFacility.State.OCCUPIED,
		approaching: Boolean = true,
		pathSetUpToward: Boolean = false,
		extendedBeyond: Boolean = false,
		awaitingExtension: Boolean = false
	) = BlockInputObservation(
		blockId = "b1",
		towardSemaphoreName = "S-t1",
		candidateTargets = semaphoreCandidates("sep"),
		state = state,
		ownerTrainId = "t1",
		isApproachingThisInput = approaching,
		pathSetUpTowardThisInput = pathSetUpToward,
		pathAlreadyExtendedBeyond = extendedBeyond,
		awaitingRouteExtension = awaitingExtension
	)

	private fun outcomeWithBlockInput(
		input: BlockInputObservation,
		inner: Boolean = true
	): TickOutcome {
		val obs =
			observationWithPerceptions(
				mapOf("t1" to 5.0),
				innerBlockInputs = if (inner) listOf(input) else emptyList(),
				outerBlockInputs = if (inner) emptyList() else listOf(input)
			)
		return silentCycleOutcome(obs)
	}

	@Test
	fun `moving train approaching a not-yet-extended occupied block input is an empty plan, not ALL_MOVING`() {
		assertThat(outcomeWithBlockInput(blockInput())).isEqualTo(TickOutcome.TIMEOUT_NOOP)
		assertThat(outcomeWithBlockInput(blockInput(), inner = false)).isEqualTo(TickOutcome.TIMEOUT_NOOP)
	}

	@Test
	fun `moving train approaching a reserved block with path set up toward it is an empty plan, not ALL_MOVING`() {
		val input = blockInput(state = TrackFacility.State.RESERVED, pathSetUpToward = true)

		assertThat(outcomeWithBlockInput(input)).isEqualTo(TickOutcome.TIMEOUT_NOOP)
	}

	@Test
	fun `moving train awaiting route extension is an empty plan even when the path looks extended`() {
		val input = blockInput(extendedBeyond = true, awaitingExtension = true)

		assertThat(outcomeWithBlockInput(input)).isEqualTo(TickOutcome.TIMEOUT_NOOP)
	}

	@Test
	fun `block inputs that are extended, not approaching or free do not block ALL_MOVING`() {
		val inputs =
			listOf(
				blockInput(extendedBeyond = true),
				blockInput(approaching = false),
				blockInput(state = TrackFacility.State.RESERVED, pathSetUpToward = true, extendedBeyond = true),
				blockInput(state = TrackFacility.State.RESERVED, pathSetUpToward = false),
				blockInput(state = TrackFacility.State.FREE)
			)
		inputs.forEach {
			assertThat(outcomeWithBlockInput(it)).isEqualTo(TickOutcome.LLM_SILENT_ALL_MOVING)
		}
	}

	@Test
	fun `silent cycle with one standing train is an empty plan`() {
		assertNoToolCallCycle(silentCycleRecord(observationWithPerceptions(mapOf("t1" to 5.0, "t2" to 0.0))))
	}

	@Test
	fun `silent cycle with a train lacking perception is an empty plan`() {
		assertNoToolCallCycle(
			silentCycleRecord(
				observationWithPerceptions(mapOf("t1" to 5.0, "t2" to 5.0), withoutPerception = setOf("t2"))
			)
		)
	}

	@Test
	fun `silent cycle with a queued train is an empty plan even when all active trains move`() {
		var returned: List<DispatchDecision>? = null

		val record =
			silentCycleRecord(
				observationWithPerceptions(
					mapOf("t1" to 5.0),
					unapprovedTrains = listOf(QueuedTrainObservation("Train #1", "A", "B"))
				)
			) { returned = it }

		assertNoToolCallCycle(record)
		// Issue #1413: nothing admits the queued train; it waits at its entry signal.
		assertThat(returned).isNotNull().isEmpty()
	}

	@Test
	fun `silent cycle with a moving train that has no path ahead is an empty plan`() {
		assertNoToolCallCycle(
			silentCycleRecord(observationWithPerceptions(mapOf("t1" to 5.0), withoutSignalAhead = setOf("t1")))
		)
	}

	@Test
	fun `non-empty decisions from the LLM are returned as-is`() {
		val decisions = listOf(DispatchDecision.NoAction)
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } returns decisions

		val result = runBlocking { adapter(koogAgent).plan(observation) }

		assertThat(result).containsExactly(DispatchDecision.NoAction)
	}

	@Test
	fun `empty decisions with no tool emission return nothing (no rule fallback, Issue 1413)`() {
		// SP2c.6 (#829): the actuator tools emit to the SinkHolder seam, not to a return value
		// observed here. An empty decision list from decideAsync with NO tool emission means the
		// LLM truly did nothing this cycle. Since #1413 nothing acts on top of it.
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } returns emptyList()

		val result = runBlocking { adapter(koogAgent).plan(observation) }

		assertThat(result).isEmpty()
	}

	@Test
	fun `an empty decision list with a tool emission is an acting cycle (SP2c6 SinkHolder counter)`() {
		// SP2c.6 (#829): when the LLM acts via its actuator tools, the decisions are already posted
		// to the queue through sinkHolder.current; decideAsync still returns empty. The per-cycle
		// emission counter detects this and classifies the cycle as acting.
		val sinkHolder = SinkHolder()
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			sinkHolder.emit(DispatchAction.ApproveTrain("T-1"))
			emptyList()
		}
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent, sinkHolder = sinkHolder)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		val result = runBlocking { planAdapter.plan(observation) }

		assertThat(result).isEmpty()
		assertThat(recorded.single().outcome).isEqualTo(TickOutcome.LLM_ACTIONS)
	}

	@Test
	fun `a timeout returns nothing and reports TIMEOUT_NOOP with DEADLINE_MISS`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			delay(500)
			emptyList()
		}
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent, Duration.ofMillis(50))
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		val result = runBlocking { planAdapter.plan(observation) }

		assertThat(result).isEmpty()
		coVerify(exactly = 1) { koogAgent.decideAsync(any()) }
		assertThat(recorded.single().outcome).isEqualTo(TickOutcome.TIMEOUT_NOOP)
		assertThat(recorded.single().timeoutNoOpCause).isEqualTo(TimeoutNoOpCause.DEADLINE_MISS)
	}

	@Test
	fun `a thrown exception returns nothing and reports LLM_EXCEPTION`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } throws RuntimeException("boom")
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		val result = runBlocking { planAdapter.plan(observation) }

		assertThat(result).isEmpty()
		assertThat(recorded.single().outcome).isEqualTo(TickOutcome.LLM_EXCEPTION)
		assertThat(recorded.single().timeoutNoOpCause).isNull()
	}

	@Test
	fun `a thrown CancellationException propagates`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } throws CancellationException("cancelled")

		assertFailure { runBlocking { adapter(koogAgent).plan(observation) } }
			.isInstanceOf<CancellationException>()
	}

	@Test
	fun `TimeoutCancellationException from withTimeout is caught, not re-thrown as a bare CancellationException`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			delay(500)
			emptyList()
		}

		// Should NOT throw: TimeoutCancellationException (a CancellationException subtype) must
		// be handled by the earlier, more specific catch block, not re-thrown by the generic one.
		val result =
			runBlocking { adapter(koogAgent, Duration.ofMillis(50)).plan(observation) }
		assertThat(result).isEmpty()
	}

	// ── Idle-station classification (Issue #834) ──────────────────────────────

	/**
	 * Issue #834: the project owner reported a correct "nothing to do" LLM cycle on an empty
	 * station being mis-scored as a rule-based-fallback run failure
	 * (`fallback: reason=EMPTY_NO_TOOLS ... ollamaSuccessRate=27%`). An idle station — no
	 * approved (active) trains and no unapproved (queued) trains — with no LLM emissions must be
	 * reported as [TickOutcome.LLM_NO_OP] and the fallback dispatcher must never be consulted.
	 */
	@Test
	@DisplayName("idle station (no active or queued trains) with no LLM emissions reports LLM_NO_OP, not RULE_FALLBACK")
	fun `idle station with no LLM emissions reports LLM_NO_OP and skips fallback`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } returns emptyList()
		val recorded = mutableListOf<TickRecord>()
		val idleObservation = observationWithQueue(unapprovedTrains = emptyList(), approvedTrainCount = 0)
		val planAdapter = adapter(koogAgent)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		val result = runBlocking { planAdapter.plan(idleObservation) }

		assertThat(result).isEmpty()
		assertThat(recorded).hasSize(1)
		assertThat(recorded.first().outcome).isEqualTo(TickOutcome.LLM_NO_OP)
	}

	/**
	 * Issue #1413 (traffic-simulation-expert ruling, ending 3): a silent answer on a station that is not idle used to
	 * consult the rule fallback as an oracle (#927: `LLM_SILENT_NONACTIONABLE` or `RULE_FALLBACK`). The fallback is gone,
	 * and an observation-only "nothing legal to do" predicate would bring the rule dispatcher back as that oracle, so the
	 * cycle is an empty plan: `TIMEOUT_NOOP` with `NO_TOOL_CALL`, counted under `SilentCycleCause.NO_TOOL_CALL`.
	 */
	@Test
	@DisplayName("non-idle station, no emissions: an empty plan, nothing acts (no oracle, Issue #1413)")
	fun `non-idle station with no LLM emissions is an empty plan and nothing acts`() {
		val record =
			silentCycleRecord(observationWithQueue(unapprovedTrains = emptyList(), approvedTrainCount = 1)) {
				assertThat(it).isEmpty()
			}

		assertNoToolCallCycle(record)
		assertThat(record.outcome).isNotEqualTo(TickOutcome.LLM_SILENT_NONACTIONABLE)
	}

	@Test
	@DisplayName("non-idle station with a queued train, no emissions: an empty plan, nobody admits the train")
	fun `non-idle station with a queued train and no LLM emissions is an empty plan`() {
		val record =
			silentCycleRecord(
				observationWithQueue(
					unapprovedTrains = listOf(QueuedTrainObservation("Train #1", "A", "B")),
					approvedTrainCount = 0
				)
			) { assertThat(it).isEmpty() }

		assertNoToolCallCycle(record)
	}

	/**
	 * [SimulationSnapshot.EMPTY] is the pre-first-capture sentinel — it carries no train
	 * positions and therefore *looks* idle without being a real idle tick (e.g. the very first
	 * cycle before [cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort.captureSnapshot] has
	 * ever run on the kDisco thread). A cycle observing it must NOT be scored as a successful
	 * no-op ([TickOutcome.LLM_NO_OP]): the `isIdleStation` sentinel guard makes it an empty plan
	 * (Issue #1413), still not a success, so the #834 guard's intent is preserved.
	 */
	@Test
	@DisplayName("SimulationSnapshot.EMPTY sentinel with no emissions is not scored as LLM_NO_OP (guard)")
	fun `EMPTY sentinel snapshot with no emissions is not scored as LLM_NO_OP`() {
		assertNoToolCallCycle(silentCycleRecord(observation) { assertThat(it).isEmpty() })
	}

	/**
	 * `SinkHolder.tryEmit` counts [DispatchAction.NoOp] as "acted" so the fallback correctly does
	 * not run on top of it (see [SinkHolder]'s KDoc), but an emission set consisting *only* of
	 * `no_op` is a no-op tick, not an action tick — it must be reported as [TickOutcome.LLM_NO_OP],
	 * not [TickOutcome.LLM_ACTIONS] (Issue #834, required change 2).
	 */
	@Test
	@DisplayName("an explicit no_op-only emission reports LLM_NO_OP, not LLM_ACTIONS")
	fun `only NoOp emissions report LLM_NO_OP`() {
		val sinkHolder = SinkHolder()
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			sinkHolder.emit(DispatchAction.NoOp)
			emptyList()
		}
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent, sinkHolder = sinkHolder)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		val result = runBlocking { planAdapter.plan(observation) }

		assertThat(result).isEmpty()
		assertThat(recorded).hasSize(1)
		assertThat(recorded.first().outcome).isEqualTo(TickOutcome.LLM_NO_OP)
	}

	@Test
	@DisplayName("a no_op emission alongside a real action still reports LLM_ACTIONS")
	fun `NoOp plus a real action reports LLM_ACTIONS`() {
		val sinkHolder = SinkHolder()
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			sinkHolder.emit(DispatchAction.NoOp)
			sinkHolder.emit(DispatchAction.ApproveTrain("T-1"))
			emptyList()
		}
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent, sinkHolder = sinkHolder)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		runBlocking { planAdapter.plan(observation) }

		assertThat(recorded).hasSize(1)
		assertThat(recorded.first().outcome).isEqualTo(TickOutcome.LLM_ACTIONS)
	}

	/**
	 * P3 — no non-LLM component originates a [DispatchDecision.ApproveTrain] during an LLM run
	 * (SP2c.8, Issue #831 — admission safety net deleted).
	 *
	 * The old `maybeForceAdmission()` would have force-posted [DispatchDecision.ApproveTrain]
	 * after every successful LLM cycle. With it removed, the command queue stays empty even
	 * when the LLM emits a no_op (via tools) while trains are queued and capacity is free.
	 */
	@Test
	@DisplayName("P3 — no non-LLM component originates ApproveTrain when LLM acts via tools (SP2c.8 #831)")
	fun `P3 LLM tool emission does not cause force-approval of queued trains`() {
		val sinkHolder = SinkHolder()
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			// LLM emits a no_op via tool — actedThisCycle() returns true, success path taken
			sinkHolder.emit(DispatchAction.NoOp)
			emptyList()
		}
		val observation =
			observationWithQueue(
				unapprovedTrains = listOf(QueuedTrainObservation("Train #1", "A", "B")),
				approvedTrainCount = 0
			)

		val decisions =
			runBlocking {
				adapter(koogAgent, sinkHolder = sinkHolder)
					.plan(observation)
			}

		// No ApproveTrain was force-returned — maybeForceAdmission is deleted (P3). Since Issue #1620 the adapter
		// holds no command queue it could post to; the cycle's returned decisions are its only output.
		assertThat(decisions).isEmpty()
		// LLM acted via tools → fallback was NOT invoked
	}

	// ── tickListener (SP2c.20 follow-up, Issue #843) ──────────────────────────

	@Test
	@DisplayName("tickListener fires TickOutcome.LLM_ACTIONS when the LLM acts via tools")
	fun `tickListener fires LLM_ACTIONS on tool emission success`() {
		val sinkHolder = SinkHolder()
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			sinkHolder.emit(DispatchAction.ApproveTrain("T-1"))
			emptyList()
		}
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent, sinkHolder = sinkHolder)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		runBlocking { planAdapter.plan(observation) }

		assertThat(recorded).hasSize(1)
		assertThat(recorded.first().outcome).isEqualTo(TickOutcome.LLM_ACTIONS)
	}

	@Test
	@DisplayName("tickListener fires TIMEOUT_NOOP with NO_TOOL_CALL on an empty plan")
	fun `tickListener fires an empty-plan TIMEOUT_NOOP on a silent non-idle cycle`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } returns emptyList()
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		runBlocking { planAdapter.plan(observation) }

		assertThat(recorded).hasSize(1)
		assertNoToolCallCycle(recorded.first())
	}

	@Test
	@DisplayName("tickListener fires TIMEOUT_NOOP with DEADLINE_MISS on a timeout")
	fun `tickListener fires TIMEOUT_NOOP on a timeout`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			delay(500)
			emptyList()
		}
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent, Duration.ofMillis(50))
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		runBlocking { planAdapter.plan(observation) }

		assertThat(recorded).hasSize(1)
		assertThat(recorded.first().outcome).isEqualTo(TickOutcome.TIMEOUT_NOOP)
		assertThat(recorded.first().timeoutNoOpCause).isEqualTo(TimeoutNoOpCause.DEADLINE_MISS)
	}

	@Test
	@DisplayName("tickListener fires LLM_EXCEPTION on an exception, and plan() does not throw")
	fun `tickListener fires LLM_EXCEPTION on an exception`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } throws RuntimeException("llm boom")
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		runBlocking { planAdapter.plan(observation) }

		assertThat(recorded).hasSize(1)
		assertThat(recorded.first().outcome).isEqualTo(TickOutcome.LLM_EXCEPTION)
	}

	/**
	 * Issue #713 retired the legacy two-callback cycle-listener slot, so every observer —
	 * `MeasuringPlanAdapter` included — now shares the one [PlannerTickListener] seam. This test
	 * guards the property that made that migration safe: a second registration does not displace
	 * the first, both see the same tick.
	 */
	@Test
	@DisplayName("two registered tick listeners both fire without interfering")
	fun `two tick listeners both fire without interfering`() {
		val sinkHolder = SinkHolder()
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			sinkHolder.emit(DispatchAction.ApproveTrain("T-1"))
			emptyList()
		}
		val planAdapter = adapter(koogAgent, sinkHolder = sinkHolder)

		val firstRecorded = mutableListOf<TickRecord>()
		planAdapter.addTickListener(PlannerTickListener { firstRecorded.add(it) })
		val recorded = mutableListOf<TickRecord>()
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		runBlocking { planAdapter.plan(observation) }

		assertThat(firstRecorded).hasSize(1)
		assertThat(firstRecorded.first().outcome).isEqualTo(TickOutcome.LLM_ACTIONS)
		assertThat(recorded).hasSize(1)
		assertThat(recorded.first().outcome).isEqualTo(TickOutcome.LLM_ACTIONS)
	}

	/**
	 * Issue #847 round 4 (R4-2): agent creation used to sit **outside** `plan()`'s `try`, so a
	 * failure inside [KoogAgentFactory.createAgent] — which runs `OllamaModelPrewarmer.warmUp`, i.e.
	 * real network I/O — escaped `plan()` entirely.
	 *
	 * That mattered far more than a lost cycle: the exception propagated out of
	 * `AgentLoopDriver.runCycle()` into a bare `while (isSimActive())` loop running on a daemon
	 * thread with no uncaught-exception handler, killing the dispatcher for the rest of the run
	 * while the simulation ticked on to its requested end time and still exited 0.
	 *
	 * A creation failure must behave like every other LLM failure: reported to every registered
	 * tick listener as [TickOutcome.LLM_EXCEPTION] (Issue #1413 ruling, decision 5), with nothing
	 * acting in its place. It does not feed the circuit breaker (out of #1413's scope).
	 */
	@Test
	fun `agent creation failure is an LLM_EXCEPTION silent cycle instead of escaping plan`() {
		val agentFactory = mockk<KoogAgentFactory>()
		coEvery { agentFactory.createAgent(any()) } throws IllegalStateException("Ollama unreachable")
		val planAdapter =
			KoogAgentPlanAdapter(
				agentFactory,
				mockk<DefaultSimulationContext>(),
				Duration.ofSeconds(30),
				CorrelationCycleCounter(),
				SinkHolder()
			)
		val recorded = mutableListOf<TickRecord>()
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		val result = runBlocking { planAdapter.plan(observation) }

		assertThat(result, "decisions returned").isEmpty()
		assertThat(recorded, "tick records").hasSize(1)
		assertThat(recorded.first().outcome).isEqualTo(TickOutcome.LLM_EXCEPTION)
		assertThat(recorded.first().latencyMs).isNull()
		assertThat(recorded.first().nextSectionOffers, name = "no cycle message, no offer counted").isNull()
	}

	// ── Bounded retry and circuit breaker (Issue #1058) ────────────────────────

	@Test
	@DisplayName(
		"a plain exception is retried once within the same cycle and a succeeding retry returns the LLM's decisions"
	)
	fun `a plain exception is retried once and a succeeding retry returns LLM decisions`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } throws
			RuntimeException("transient") andThen
			listOf(DispatchDecision.NoAction)

		val result = runBlocking { adapter(koogAgent).plan(observation) }

		assertThat(result).containsExactly(DispatchDecision.NoAction)
		coVerify(exactly = 2) { koogAgent.decideAsync(any()) }
	}

	@Test
	@DisplayName("a plain exception that fails again on retry reports one LLM_EXCEPTION tick and nothing acts")
	fun `a plain exception failing again on retry reports the tick once`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } throws RuntimeException("boom")
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		val result = runBlocking { planAdapter.plan(observation) }

		assertThat(result).isEmpty()
		coVerify(exactly = 2) { koogAgent.decideAsync(any()) }
		assertThat(recorded).hasSize(1)
		assertThat(recorded.first().outcome).isEqualTo(TickOutcome.LLM_EXCEPTION)
	}

	@Test
	@DisplayName("a timeout is never retried within one plan() call")
	fun `a timeout is never retried within one plan call`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			delay(500)
			emptyList()
		}

		runBlocking { adapter(koogAgent, Duration.ofMillis(50)).plan(observation) }

		coVerify(exactly = 1) { koogAgent.decideAsync(any()) }
	}

	@Test
	@DisplayName("sustained timeouts open the breaker after failureThreshold cycles, then the LLM is skipped entirely")
	fun `sustained timeouts open the breaker and further cycles skip the LLM`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			delay(500)
			emptyList()
		}
		val breaker = LlmCircuitBreaker(failureThreshold = 2, cooldownSeconds = 60.0)
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent, Duration.ofMillis(50), circuitBreaker = breaker)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		runBlocking {
			planAdapter.plan(observationAt(0.0))
			planAdapter.plan(observationAt(1.0))
		}
		assertThat(breaker.state).isEqualTo(LlmCircuitBreaker.State.OPEN)
		coVerify(exactly = 2) { koogAgent.decideAsync(any()) }

		// Breaker is now OPEN and the cooldown (60s) has not elapsed — this cycle must not call the
		// LLM at all. Issue #1413: it is a silent cycle, TIMEOUT_NOOP with CIRCUIT_OPEN, and nothing acts.
		val result = runBlocking { planAdapter.plan(observationAt(2.0)) }

		assertThat(result).isEmpty()
		coVerify(exactly = 2) { koogAgent.decideAsync(any()) }
		assertThat(recorded.map { it.timeoutNoOpCause }).containsExactly(
			TimeoutNoOpCause.DEADLINE_MISS,
			TimeoutNoOpCause.DEADLINE_MISS,
			TimeoutNoOpCause.CIRCUIT_OPEN
		)
		assertThat(recorded.last().outcome).isEqualTo(TickOutcome.TIMEOUT_NOOP)
	}

	@Test
	@DisplayName("a threshold of 1 opens the breaker after a single failure (configurable)")
	fun `a threshold of 1 opens the breaker after a single failure`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } throws RuntimeException("boom")
		val breaker = LlmCircuitBreaker(failureThreshold = 1, cooldownSeconds = 60.0)
		val planAdapter = adapter(koogAgent, circuitBreaker = breaker)

		runBlocking { planAdapter.plan(observationAt(0.0)) }

		assertThat(breaker.state).isEqualTo(LlmCircuitBreaker.State.OPEN)
	}

	@Test
	@DisplayName("once the cooldown elapses, the breaker probes once and a successful probe closes it")
	fun `after the cooldown elapses a successful probe closes the breaker`() {
		// Calls 1 and 2 are cycle 1's initial attempt and its bounded retry (both must fail to
		// open a failureThreshold=1 breaker as a single cycle-level failure); call 3 is cycle 2's
		// HALF_OPEN probe, which must succeed.
		var callCount = 0
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			callCount++
			if (callCount <= 2) throw RuntimeException("boom") else listOf(DispatchDecision.NoAction)
		}
		val breaker = LlmCircuitBreaker(failureThreshold = 1, cooldownSeconds = 60.0)
		val planAdapter = adapter(koogAgent, circuitBreaker = breaker)

		runBlocking { planAdapter.plan(observationAt(0.0)) }
		assertThat(breaker.state).isEqualTo(LlmCircuitBreaker.State.OPEN)

		// Cycle 2, well past the 60s cooldown: the probe attempt reaches decideAsync (call 3, a
		// successful cycle returning a real decision).
		val result = runBlocking { planAdapter.plan(observationAt(100.0)) }

		assertThat(result).containsExactly(DispatchDecision.NoAction)
		assertThat(breaker.state).isEqualTo(LlmCircuitBreaker.State.CLOSED)
		coVerify(exactly = 3) { koogAgent.decideAsync(any()) }
	}

	@Test
	@DisplayName(
		"consecutive OPEN-window breaker skips still advance the correlation cycle (#1073 review round)"
	)
	fun `consecutive breaker skips advance the correlation cycle`() {
		// Issue #1413: a skip posts nothing any more, so the advance is read from the correlation-cycle clock
		// (Issue #1620: the context's CorrelationCycleCounter, no longer the queue's map).
		val koogAgent = mockk<KoogDispatchAgent>()
		val cycles = CorrelationCycleCounter()
		val breaker = LlmCircuitBreaker(failureThreshold = 1, cooldownSeconds = 60.0)
		breaker.recordFailure(0.0)
		assertThat(breaker.state).isEqualTo(LlmCircuitBreaker.State.OPEN)
		val planAdapter = adapter(koogAgent, correlationCycles = cycles, circuitBreaker = breaker)

		val result1 = runBlocking { planAdapter.plan(observationAt(1.0)) }
		val tick1 = cycles.current()

		val result2 = runBlocking { planAdapter.plan(observationAt(2.0)) }
		val tick2 = cycles.current()

		assertThat(result1).isEmpty()
		assertThat(result2).isEmpty()
		assertThat(tick2).isNotEqualTo(tick1)
	}

	// ── Review round of Issue #1058: partial-emission safety and accounting ────

	/**
	 * F3 (review round of #1058): a cycle that already emitted an actuator action must not be
	 * retried and must not be layered with a fallback. The emission is already posted to the
	 * queue — a retry could double-dispatch a second action for the same train, and the fallback
	 * would double-dispatch its own independently-decided one on top (the exact regression the
	 * "Fallback priority" KDoc's double-dispatch guard exists to prevent, now extended from the
	 * success path to the failure paths).
	 *
	 * [runPartialEmissionCycleAndAssertSuppressed] holds the shared scenario and assertions; the
	 * two tests differ only in HOW the cycle fails after its emission.
	 */
	@Test
	@DisplayName("a throw after a partial emission keeps the emissions: no retry, no fallback")
	fun `a throw after a partial emission skips retry and fallback`() {
		runPartialEmissionCycleAndAssertSuppressed { throw RuntimeException("transient") }
	}

	@Test
	@DisplayName("a timeout after a partial emission also suppresses the fallback for that cycle")
	fun `a timeout after a partial emission skips fallback`() {
		runPartialEmissionCycleAndAssertSuppressed(
			afterEmission = { delay(500) },
			inferenceTimeout = Duration.ofMillis(50)
		)
	}

	/**
	 * Runs one cycle whose mocked agent emits an [DispatchAction.ApproveTrain] and then fails the
	 * way [afterEmission] says (throws immediately, or stalls past [inferenceTimeout]), and
	 * asserts the shared partial-emission contract: the failure reaches the breaker as a health
	 * signal, but the cycle is accounted through the emission classification (an ApproveTrain
	 * was emitted → [TickOutcome.LLM_ACTIONS]), the already-posted emissions are the cycle's
	 * whole result, and neither a retry nor the fallback may run on top of them.
	 */
	private fun runPartialEmissionCycleAndAssertSuppressed(
		inferenceTimeout: Duration = Duration.ofSeconds(30),
		afterEmission: suspend () -> Unit
	) {
		val sinkHolder = SinkHolder()
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			// The LLM approved a train via its actuator tools, then the cycle failed — a real
			// pattern under overload, where a tool call lands just before a network fault.
			sinkHolder.emit(DispatchAction.ApproveTrain("T-1"))
			afterEmission()
			emptyList()
		}
		val breaker = LlmCircuitBreaker(failureThreshold = 5, cooldownSeconds = 60.0)
		val recorded = mutableListOf<TickRecord>()
		val planAdapter =
			adapter(
				koogAgent,
				inferenceTimeout,
				sinkHolder = sinkHolder,
				circuitBreaker = breaker
			)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		val result = runBlocking { planAdapter.plan(observation) }

		assertThat(result).isEmpty()
		coVerify(exactly = 1) { koogAgent.decideAsync(any()) }
		assertThat(breaker.consecutiveFailures).isEqualTo(1)
		assertThat(recorded).hasSize(1)
		assertThat(recorded.first().outcome).isEqualTo(TickOutcome.LLM_ACTIONS)
	}

	@Test
	@DisplayName("a failure after a no_op-only emission reports LLM_NO_OP, not LLM_ACTIONS")
	fun `a failure after a no-op-only emission reports LLM_NO_OP`() {
		val sinkHolder = SinkHolder()
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			sinkHolder.emit(DispatchAction.NoOp)
			throw RuntimeException("transient")
		}
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent, sinkHolder = sinkHolder)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		runBlocking { planAdapter.plan(observation) }

		// Same classification split as the success path (#834 required change 2): a cycle whose
		// only emission was an explicit no_op is a no-op tick even when it ended in a failure.
		assertThat(recorded).hasSize(1)
		assertThat(recorded.first().outcome).isEqualTo(TickOutcome.LLM_NO_OP)
	}

	/**
	 * F4 (review round of #1058): a HALF_OPEN probe whose coroutine is cancelled mid-inference
	 * never reaches recordSuccess/recordFailure. plan()'s try/finally must release the probe so
	 * the next cycle can probe again — otherwise the breaker grants no probe ever again and the
	 * run silently goes rule-based for the rest of its lifetime.
	 */
	@Test
	@DisplayName("a cancelled HALF_OPEN probe does not wedge the breaker")
	fun `a cancelled probe does not wedge the breaker`() {
		var call = 0
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			call++
			when (call) {
				// Cycle 1: initial attempt and its bounded retry, both failing — opens a
				// failureThreshold=1 breaker as one cycle-level failure.
				1, 2 -> throw RuntimeException("boom")
				// Cycle 2: the HALF_OPEN probe, cancelled from the outside mid-inference.
				3 -> throw CancellationException("parent cancelled mid-probe")
				// Cycle 3: the probe re-granted after abandonProbe, this time completing.
				else -> listOf(DispatchDecision.NoAction)
			}
		}
		val breaker = LlmCircuitBreaker(failureThreshold = 1, cooldownSeconds = 60.0)
		val planAdapter = adapter(koogAgent, circuitBreaker = breaker)

		runBlocking { planAdapter.plan(observationAt(0.0)) }
		assertThat(breaker.state).isEqualTo(LlmCircuitBreaker.State.OPEN)

		assertFailure { runBlocking { planAdapter.plan(observationAt(100.0)) } }
			.isInstanceOf<CancellationException>()
		assertThat(breaker.state).isEqualTo(LlmCircuitBreaker.State.HALF_OPEN)

		val result = runBlocking { planAdapter.plan(observationAt(101.0)) }

		assertThat(result).containsExactly(DispatchDecision.NoAction)
		assertThat(breaker.state).isEqualTo(LlmCircuitBreaker.State.CLOSED)
		coVerify(exactly = 4) { koogAgent.decideAsync(any()) }
	}

	/**
	 * R2 (review round of #1058): a breaker-skip cycle makes no LLM call, so the only
	 * emission-counter reset it gets is the one at the top of plan(). The stale counter from the
	 * previous cycle must be cleared there — otherwise the skip cycle's history entry (and its
	 * tick accounting) records the *previous* cycle's actions as if this cycle had acted.
	 */
	@Test
	@DisplayName("a breaker-skip cycle reports TIMEOUT_NOOP with CIRCUIT_OPEN, null latency and no stale emissions")
	fun `a breaker-skip cycle reports null latency and no stale emissions`() {
		val sinkHolder = SinkHolder()
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			sinkHolder.emit(DispatchAction.ApproveTrain("T-1"))
			delay(500)
			emptyList()
		}
		val breaker = LlmCircuitBreaker(failureThreshold = 1, cooldownSeconds = 60.0)
		val history = CycleHistory(capacity = 10)
		val recorded = mutableListOf<TickRecord>()
		val planAdapter =
			adapter(
				koogAgent,
				Duration.ofMillis(50),
				sinkHolder = sinkHolder,
				circuitBreaker = breaker,
				cycleHistory = history
			)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		// Cycle 1 emits a partial action and times out: the breaker (threshold 1) opens, and
		// the emission counter still holds that action when the cycle ends.
		runBlocking { planAdapter.plan(observationAt(0.0)) }
		assertThat(breaker.state).isEqualTo(LlmCircuitBreaker.State.OPEN)

		// Cycle 2 hits the OPEN window: the LLM is skipped entirely. No inference was
		// attempted, so the tick's latency is null (the getOrCreateAgent-failure convention),
		// and the history entry for this cycle must carry no actions of its own.
		runBlocking { planAdapter.plan(observationAt(1.0)) }

		assertThat(recorded).hasSize(2)
		val skipRecord = recorded.last()
		assertThat(skipRecord.outcome).isEqualTo(TickOutcome.TIMEOUT_NOOP)
		assertThat(skipRecord.timeoutNoOpCause).isEqualTo(TimeoutNoOpCause.CIRCUIT_OPEN)
		assertThat(skipRecord.latencyMs).isNull()
		assertThat(skipRecord.nextSectionOffers, name = "no cycle message, no offer counted").isNull()
		assertThat(history.snapshot().last().outcome).isEqualTo(TickOutcome.TIMEOUT_NOOP)
		assertThat(history.snapshot().last().actions).isEmpty()
	}

	/**
	 * A creation failure must not poison the adapter: the next cycle retries. Without this, one
	 * transient Ollama hiccup at startup would demote a whole 600 s measurement run to rule-based.
	 */
	@Test
	fun `a later cycle retries agent creation after an earlier failure`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } returns listOf(DispatchDecision.NoAction)
		val agentFactory = mockk<KoogAgentFactory>()
		coEvery { agentFactory.createAgent(any()) } throws IllegalStateException("transient") andThen koogAgent
		val planAdapter =
			KoogAgentPlanAdapter(
				agentFactory,
				mockk<DefaultSimulationContext>(),
				Duration.ofSeconds(30),
				CorrelationCycleCounter(),
				SinkHolder()
			)

		val first = runBlocking { planAdapter.plan(observation) }
		val second = runBlocking { planAdapter.plan(observation) }

		assertThat(first, "first cycle acts on nothing").isEmpty()
		assertThat(second, "second cycle reaches the LLM").containsExactly(DispatchDecision.NoAction)
	}

	// ── Cycle latency (Issue #834, SP2c.11) ────────────────────────────────────
	//
	// Every reported TickRecord must carry a non-null, non-negative latencyMs — including the
	// timeout ending, where the elapsed time IS the deadline (a real, interesting measurement,
	// not a missing one). Tests assert only `>= 0` / non-null, never a tight bound, per the
	// no-clock-flakiness rule.

	@Test
	@DisplayName("a successful LLM_ACTIONS cycle reports a non-null, non-negative latency")
	fun `successful cycle reports non-null non-negative latency`() {
		val sinkHolder = SinkHolder()
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			sinkHolder.emit(DispatchAction.ApproveTrain("T-1"))
			emptyList()
		}
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent, sinkHolder = sinkHolder)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		runBlocking { planAdapter.plan(observation) }

		assertThat(recorded).hasSize(1)
		assertThat(recorded.first().outcome).isEqualTo(TickOutcome.LLM_ACTIONS)
		assertThat(recorded.first().latencyMs).isNotNull()
		assertThat(recorded.first().latencyMs!!).isGreaterThanOrEqualTo(0L)
	}

	@Test
	@DisplayName("an idle-station LLM_NO_OP cycle reports a non-null, non-negative latency")
	fun `idle no-op cycle reports non-null non-negative latency`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } returns emptyList()
		val recorded = mutableListOf<TickRecord>()
		val idleObservation = observationWithQueue(unapprovedTrains = emptyList(), approvedTrainCount = 0)
		val planAdapter = adapter(koogAgent)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		runBlocking { planAdapter.plan(idleObservation) }

		assertThat(recorded).hasSize(1)
		assertThat(recorded.first().outcome).isEqualTo(TickOutcome.LLM_NO_OP)
		assertThat(recorded.first().latencyMs).isNotNull()
		assertThat(recorded.first().latencyMs!!).isGreaterThanOrEqualTo(0L)
	}

	@Test
	@DisplayName("a non-idle empty-plan cycle reports a non-null, non-negative latency")
	fun `non-idle empty-plan cycle reports non-null non-negative latency`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } returns emptyList()
		val recorded = mutableListOf<TickRecord>()
		val nonIdleObservation = observationWithQueue(unapprovedTrains = emptyList(), approvedTrainCount = 1)
		val planAdapter = adapter(koogAgent)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		runBlocking { planAdapter.plan(nonIdleObservation) }

		assertThat(recorded).hasSize(1)
		assertNoToolCallCycle(recorded.first())
		assertThat(recorded.first().latencyMs).isNotNull()
		assertThat(recorded.first().latencyMs!!).isGreaterThanOrEqualTo(0L)
	}

	@Test
	@DisplayName("a timed-out cycle reports a non-null, non-negative latency — the measured elapsed time IS the deadline")
	fun `timed-out cycle reports non-null non-negative latency`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			delay(500)
			emptyList()
		}
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent, Duration.ofMillis(50))
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		runBlocking { planAdapter.plan(observation) }

		assertThat(recorded).hasSize(1)
		assertThat(recorded.first().outcome).isEqualTo(TickOutcome.TIMEOUT_NOOP)
		assertThat(recorded.first().latencyMs).isNotNull()
		assertThat(recorded.first().latencyMs!!).isGreaterThanOrEqualTo(0L)
	}

	@Test
	@DisplayName("an exception thrown during inference reports a non-null, non-negative latency")
	fun `exception during inference reports non-null non-negative latency`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } throws RuntimeException("boom")
		val recorded = mutableListOf<TickRecord>()
		val planAdapter = adapter(koogAgent)
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })

		runBlocking { planAdapter.plan(observation) }

		assertThat(recorded).hasSize(1)
		assertThat(recorded.first().outcome).isEqualTo(TickOutcome.LLM_EXCEPTION)
		assertThat(recorded.first().latencyMs).isNotNull()
		assertThat(recorded.first().latencyMs!!).isGreaterThanOrEqualTo(0L)
	}

	@Test
	@DisplayName("a slower cycle reports a greater or equal latency than a faster one (relative ordering, no tight bound)")
	fun `slower cycle reports greater or equal latency than a faster one`() {
		val fastAgent = mockk<KoogDispatchAgent>()
		coEvery { fastAgent.decideAsync(any()) } returns emptyList()
		val slowAgent = mockk<KoogDispatchAgent>()
		coEvery { slowAgent.decideAsync(any()) } coAnswers {
			delay(80)
			emptyList()
		}
		val fastObservation = observationWithQueue(unapprovedTrains = emptyList(), approvedTrainCount = 1)
		val slowObservation = observationWithQueue(unapprovedTrains = emptyList(), approvedTrainCount = 1)

		val fastRecorded = mutableListOf<TickRecord>()
		val fastAdapter = adapter(fastAgent)
		fastAdapter.addTickListener(PlannerTickListener { fastRecorded.add(it) })
		runBlocking { fastAdapter.plan(fastObservation) }

		val slowRecorded = mutableListOf<TickRecord>()
		val slowAdapter = adapter(slowAgent)
		slowAdapter.addTickListener(PlannerTickListener { slowRecorded.add(it) })
		runBlocking { slowAdapter.plan(slowObservation) }

		assertThat(slowRecorded.first().latencyMs!!)
			.isGreaterThanOrEqualTo(fastRecorded.first().latencyMs!!)
	}

	// ── Agent lifecycle (Issue #1072) ─────────────────────────────────────────

	@Test
	@DisplayName("releaseAgent closes the cached Koog agent and is idempotent")
	fun `releaseAgent closes the cached agent and is idempotent`() {
		val koogAgent = mockk<KoogDispatchAgent>(relaxUnitFun = true)
		coEvery { koogAgent.decideAsync(any()) } returns listOf(DispatchDecision.NoAction)
		val planAdapter = adapter(koogAgent)

		runBlocking { planAdapter.plan(observation) }
		planAdapter.releaseAgent()
		planAdapter.releaseAgent()

		coVerify(exactly = 1) { koogAgent.close() }
	}

	@Test
	@DisplayName("after releaseAgent the next plan recreates the agent")
	fun `after releaseAgent the next plan recreates the agent`() {
		val firstAgent = mockk<KoogDispatchAgent>(relaxUnitFun = true)
		val secondAgent = mockk<KoogDispatchAgent>(relaxUnitFun = true)
		coEvery { firstAgent.decideAsync(any()) } returns listOf(DispatchDecision.NoAction)
		coEvery { secondAgent.decideAsync(any()) } returns listOf(DispatchDecision.NoAction)
		val agentFactory = mockk<KoogAgentFactory>()
		coEvery { agentFactory.createAgent(any()) } returnsMany listOf(firstAgent, secondAgent)
		val planAdapter =
			KoogAgentPlanAdapter(
				agentFactory,
				mockk<DefaultSimulationContext>(),
				Duration.ofSeconds(30),
				CorrelationCycleCounter(),
				SinkHolder()
			)

		runBlocking { planAdapter.plan(observation) }
		planAdapter.releaseAgent()
		runBlocking { planAdapter.plan(observation) }

		coVerify(exactly = 1) { firstAgent.close() }
		coVerify(exactly = 1) { firstAgent.decideAsync(any()) }
		coVerify(exactly = 1) { secondAgent.decideAsync(any()) }
		coVerify(exactly = 2) { agentFactory.createAgent(any()) }
	}

	@Test
	@DisplayName(
		"releaseAgent blocks until an in-flight agent creation finishes, then closes the created agent (#1096 review)"
	)
	fun `releaseAgent blocks until an in-flight creation finishes then closes it`() {
		val freshAgent = mockk<KoogDispatchAgent>(relaxUnitFun = true)
		coEvery { freshAgent.decideAsync(any()) } returns listOf(DispatchDecision.NoAction)
		val agentFactory = mockk<KoogAgentFactory>()
		val createEntered = CompletableDeferred<Unit>()
		// The create runs on its own thread and pauses (real delay, not gated on a release call)
		// so the main thread's releaseAgent below provably has to wait for it — releaseAgent
		// (#1096 review) takes the same agentInitMutex as getOrCreateAgent, so the create-vs-
		// release race the review's finding 2 flagged is now impossible by construction: the two
		// paths cannot interleave, only serialize.
		coEvery { agentFactory.createAgent(any()) } coAnswers {
			createEntered.complete(Unit)
			delay(200)
			freshAgent
		}
		val planAdapter =
			KoogAgentPlanAdapter(
				agentFactory,
				mockk<DefaultSimulationContext>(),
				Duration.ofSeconds(30),
				CorrelationCycleCounter(),
				SinkHolder()
			)

		val planThread = Thread { runBlocking { planAdapter.plan(observation) } }
		planThread.start()
		runBlocking { createEntered.await() }

		planAdapter.releaseAgent()

		coVerify(exactly = 1) { freshAgent.close() }
		planThread.join(5_000)
	}
}
