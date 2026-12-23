/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.EmergencyChannel
import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.dispatcher.EmergencyPoster
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * `cancel_route(route, emergency = true)` from the V2 tool (Issue #1639; ADR part 2 §2.6): the tool posts an
 * `EmergencyCancel` with author `LLM` to the emergency queue as soon as it runs, outside the cycle batch and the
 * per-cycle cap; the pre-check on the snapshot the tool reads refuses only an unknown id (`NO_ROUTE_HELD`). On a
 * route its train has entered the result says that only the STOP half is carried out. Without an emergency channel,
 * or under MANUAL, nothing is posted.
 *
 * On the LLM arm the post carries its own cycle (traffic-simulation-expert ruling on the #1639 review): the id of the
 * batch the cycle hands over, and the cycle's O as both O and N, from the [RoutingHandOff] `KoogAgentFactory`
 * installs as [SinkHolder.emergencyCycleSource].
 */
class EmergencyCancelToolTest : DispatcherKoinTestBase() {
	private val queue = EmergencyCommandQueue { TICK }
	private val emitted = mutableListOf<HighLevelCommand>()
	private val holder = SinkHolder(maxActionsPerTick = 1).also { it.commandSink = { command -> emitted.add(command) } }

	private val snapshot =
		DispatchLoopSnapshot.EMPTY.copy(
			tick = TICK,
			// release_hold names a train of the snapshot (#1805).
			queuedTrains = listOf(QueuedTrainObservation("T1", "B", "A")),
			snapshot =
				SimulationSnapshot.EMPTY.copy(
					routes =
						listOf(
							RouteReading("R1", "T1", "S1", "S2", listOf("a"), entered = false),
							RouteReading("R2", "T2", "S3", "S4", listOf("b"), entered = true)
						)
				)
		)

	private fun tool(poster: EmergencyPoster? = EmergencyPoster(queue)): CancelRouteByIdTool =
		CancelRouteByIdTool(holder, V2ToolInputs(RouteTable.EMPTY, { snapshot }) { poster })

	private fun cancel(
		route: String,
		emergency: Any? = true,
		poster: EmergencyPoster? = EmergencyPoster(queue)
	): ToolResult = runBlocking { tool(poster).execute(mapOf("route" to route, "emergency" to emergency)) }

	/** The posts, carried out by a drain at the next tick with a channel that only records them. */
	private fun posted() =
		LowLevelDrain(
			LowLevelCommandQueue(),
			{ _, _, _ -> CommitResult.Done },
			emergency = EmergencyChannel(queue) { _, _ -> CommitResult.Done }
		).drainAt(TICK + 1)

	@Test
	fun `with no hand-off cycle an emergency cancel posts at once with the cycle of its snapshot, not into the batch`() {
		assertThat(cancel("R1")).isEqualTo(ToolResult.Success(EMERGENCY_POSTED))

		val commit = posted().single()
		assertThat(commit.command).isEqualTo(LowLevelCommand.EmergencyCancel("R1", ActionAuthor.LLM, 0L))
		assertThat(Triple(commit.cycleId, commit.observedTick, commit.snapshotTick)).isEqualTo(Triple(TICK, TICK, TICK))
		assertThat(emitted, name = "nothing went to the cycle batch").isEmpty()
	}

	@Test
	fun `on an entered route the result says that only the signal goes to STOP`() {
		assertThat(cancel("R2")).isEqualTo(ToolResult.Success(EMERGENCY_ENTERED))
		assertThat(posted().size).isEqualTo(1)
	}

	@Test
	fun `an unknown id is refused NO_ROUTE_HELD at O and nothing is posted`() {
		val result = cancel("R9") as ToolResult.Error

		assertThat(result.denial?.code).isEqualTo(DenialCode.NO_ROUTE_HELD)
		assertThat(posted()).isEmpty()
	}

	@Test
	fun `an emergency cancel does not spend the per-cycle cap`() {
		cancel("R1")
		cancel("R2")
		val plain =
			runBlocking {
				ReleaseHoldTool(holder, V2ToolInputs(RouteTable.EMPTY, { snapshot })).execute(
					mapOf("train" to "T1")
				)
			}

		assertThat(plain).isEqualTo(ToolResult.Success(ACCEPTED))
		assertThat(posted().size).isEqualTo(2)
	}

	@Test
	fun `without an emergency channel, or under MANUAL, the post is refused and nothing reaches the queue`() {
		val noChannel = cancel("R1", poster = null) as ToolResult.Error
		val manual =
			cancel(
				"R1",
				poster = EmergencyPoster(queue, DispatcherModeState(DispatcherMode.MANUAL))
			) as ToolResult.Error

		assertThat(listOf(noChannel.denial?.code, manual.denial?.code))
			.containsExactly(DenialCode.DROPPED_INVALID, DenialCode.DROPPED_INVALID)
		assertThat(posted()).isEmpty()
	}

	@Test
	fun `emergency false or a string false is the plain cancel`() {
		runBlocking { tool().execute(mapOf("route" to "R1", "emergency" to "false")) }

		assertThat(emitted).containsExactly(HighLevelCommand.CancelRoute("R1"))
		assertThat(posted()).isEmpty()
	}

	/** A hand-off wired as `KoogAgentFactory` wires it: commands to [RoutingHandOff.postCommands], the cycle from it. */
	private fun wiredHandOff(): RoutingHandOff =
		RoutingHandOff().also { handOff ->
			handOff.openRun()
			holder.commandSink = { command -> handOff.postCommands(listOf(command), ActionAuthor.LLM) }
			holder.emergencyCycleSource = { handOff.claimEmergencyCycle() }
			holder.runEnded = { handOff.isRunEnded }
		}

	@Test
	fun `after the run has ended an emergency cancel is not carried out and nothing is posted`() {
		wiredHandOff().endRun()

		assertThat(cancel("R1")).isEqualTo(ToolResult.Error(NOT_HANDED_OVER))
		assertThat(posted()).isEmpty()
	}

	@Test
	fun `an emergency carries its cycle's batch id and the cycle's O as O and N`() {
		val handOff = wiredHandOff()
		handOff.beginCycle(OBSERVED)

		// The tool reads the snapshot of tick 7, later than the cycle's O = 5.
		cancel("R1")
		runBlocking { ReleaseHoldTool(holder, V2ToolInputs(RouteTable.EMPTY, { snapshot })).execute(mapOf("train" to "T1")) }
		val batch = checkNotNull(handOff.handOverCycle(OBSERVED, emptyList(), ActionAuthor.LLM, ""))

		val commit = posted().single()
		assertThat(Triple(commit.cycleId, commit.observedTick, commit.snapshotTick))
			.isEqualTo(Triple(batch.cycleId, OBSERVED, OBSERVED))
	}

	@Test
	fun `an emergency-only cycle reserves an id the next batch does not reuse`() {
		val handOff = wiredHandOff()
		handOff.beginCycle(OBSERVED)
		cancel("R1")
		assertThat(handOff.handOverCycle(OBSERVED, emptyList(), ActionAuthor.LLM, ""), name = "no routed command").isNull()

		handOff.beginCycle(OBSERVED + 1)
		runBlocking { ReleaseHoldTool(holder, V2ToolInputs(RouteTable.EMPTY, { snapshot })).execute(mapOf("train" to "T1")) }
		val next = checkNotNull(handOff.handOverCycle(OBSERVED + 1, emptyList(), ActionAuthor.LLM, ""))

		assertThat(next.cycleId, name = "the next batch").isGreaterThan(posted().single().cycleId)
	}

	private companion object {
		/** The tick the cycle observed (O), before the tool's snapshot. */
		const val OBSERVED = 5L

		const val TICK = 7L
	}
}
