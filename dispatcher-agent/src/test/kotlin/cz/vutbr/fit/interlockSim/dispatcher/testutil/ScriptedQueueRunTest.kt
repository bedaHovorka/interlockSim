/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.testutil

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.agents.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.toRailwayOutcome
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.sim.metrics.RunRecord
import org.junit.jupiter.api.Test

/**
 * The finishing and classifying steps of the scripted queue adapter ([runScriptedThroughQueue], Issue
 * #1479), without a simulation.
 */
class ScriptedQueueRunTest {
	@Test
	fun `scriptedTickOutcome counts a tick of only NoAction as an LLM no_op`() {
		val approve = DispatchDecision.ApproveTrain("x")

		assertThat(scriptedTickOutcome(emptyList()), name = "nothing written").isEqualTo(TickOutcome.LLM_NO_OP)
		assertThat(scriptedTickOutcome(listOf(DispatchDecision.NoAction)), name = "one NoAction")
			.isEqualTo(TickOutcome.LLM_NO_OP)
		assertThat(scriptedTickOutcome(listOf(DispatchDecision.NoAction, DispatchDecision.NoAction)), name = "two NoAction")
			.isEqualTo(TickOutcome.LLM_NO_OP)
		assertThat(scriptedTickOutcome(listOf(DispatchDecision.NoAction, approve)), name = "NoAction and a command")
			.isEqualTo(TickOutcome.LLM_ACTIONS)
	}

	@Test
	fun `finishScriptedRun records the outcome and the expiry rows before it freezes the snapshot`() {
		val record =
			endedRecord(trainsExited = 2).copy(wholeHoldingExpiryActs = 1, tailExpiryActs = 2, requestExpiryActs = 3)

		val snapshot = recorder().finishScriptedRun(record)

		assertThat(snapshot.railwayOutcome, name = "railway outcome").isEqualTo(record.toRailwayOutcome())
		assertThat(snapshot.countedAutomatics, name = "counted automatics").isEqualTo(
			mapOf(
				CountedAutomatic.EXPIRY_WHOLE_HOLDING.name to 1L,
				CountedAutomatic.EXPIRY_OCCUPYING_TAIL.name to 2L,
				CountedAutomatic.EXPIRY_ON_REQUEST.name to 3L,
				// No sweeper is wired in a scripted run: C4-C6 cannot act, their rows stay 0.
				CountedAutomatic.SWEEP_STALE.name to 0L,
				CountedAutomatic.SWEEP_PARTIAL.name to 0L,
				CountedAutomatic.SWEEP_PHANTOM.name to 0L,
				CountedAutomatic.EMERGENCY_RESTRICTION.name to 0L,
				CountedAutomatic.WATCHDOG_STOP.name to 0L
			)
		)
		assertThat(snapshot.actionsByAuthor[ActionAuthor.EXPIRY.name], name = "EXPIRY actions").isEqualTo(6L)
		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.NATURAL_COMPLETION)
	}

	@Test
	fun `finishScriptedRun records a natural completion in which no train exited as starved`() {
		val snapshot = recorder().finishScriptedRun(endedRecord(trainsExited = 0))

		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.STARVED)
	}

	private fun recorder(): DefaultDispatcherRunRecorder =
		DefaultDispatcherRunRecorder(
			runId = "finish-scripted",
			arm = DispatcherArm.LLM_TOOL_CALLING,
			params = RunParameters(0L, 0, 0.0, Int.MAX_VALUE, "scripted:finish", null)
		)

	/** A record of a run that reached its end time naturally, with [trainsExited] trains out. */
	private fun endedRecord(trainsExited: Int): RunRecord =
		RunRecord(
			journeysCompleted = trainsExited,
			trainsEntered = 3,
			trainsExited = trainsExited,
			wrongExits = 0,
			maxConcurrentTrains = 1,
			blockTransitions = 2 * trainsExited,
			conflicts = 0,
			failedReservations = 0,
			failedReservationsByKind = emptyMap(),
			unresolvedAtRunEnd = 0,
			entryFailures = 0,
			entryFailuresByKind = emptyMap(),
			stall = null,
			expiredHoldingCount = 0,
			expiredTailCount = 0,
			staleReleaseCount = 0,
			partialReleaseCount = 0,
			capacityShownToDispatcher = null,
			topologyCapacity = null,
			unfinishedJourneys = 0,
			endTime = 120.0,
			endTimeReached = true,
			classification = RunEndClassification.NATURAL_COMPLETION
		)
}
