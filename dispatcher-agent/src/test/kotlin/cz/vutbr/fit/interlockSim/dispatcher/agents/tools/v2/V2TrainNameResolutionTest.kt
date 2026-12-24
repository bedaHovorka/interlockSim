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
import assertk.assertions.containsOnly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.trial.ChatTurn
import cz.vutbr.fit.interlockSim.dispatcher.trial.CorpusScript
import cz.vutbr.fit.interlockSim.dispatcher.trial.ModelBackend
import cz.vutbr.fit.interlockSim.dispatcher.trial.TrialJudge
import cz.vutbr.fit.interlockSim.dispatcher.trial.TrialNetwork
import cz.vutbr.fit.interlockSim.dispatcher.trial.V2TrialCorpus
import cz.vutbr.fit.interlockSim.dispatcher.trial.V2TrialRun
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The V2 tools that take a train name accept the number of a known train, bare (Issue #1805) or as `#N` (Issue #1828),
 * and emit the canonical name, and refuse an unknown or ambiguous name with the known names.
 */
class V2TrainNameResolutionTest : DispatcherKoinTestBase() {
	/** A state of a corpus run with one legal call of each tool that takes a train. */
	private class Legal(
		val snapshot: DispatchLoopSnapshot,
		val table: RouteTable,
		val held: Set<String>,
		val arguments: Map<String, String>
	)

	@Test
	fun `set_route, reroute, hold_train and release_hold take the bare number and #N for the full name`() {
		val states = legalStates(setOf("set_route", "reroute", "hold_train", "release_hold"))
		assertThat(states.keys, name = "tools with a legal state")
			.containsOnly("set_route", "reroute", "hold_train", "release_hold")

		states.forEach { (tool, legal) ->
			val full = emitted(tool, legal, legal.arguments)
			assertThat(full.size, name = "$tool accepted").isEqualTo(1)
			listOf("", "#").forEach { lead ->
				val short =
					legal.arguments.mapValues { (name, value) ->
						if (name == "train" || name == "for_train") lead + value.substringAfter('#') else value
					}
				assertThat(emitted(tool, legal, short), name = "$tool command of $short").isEqualTo(full)
			}
		}
	}

	@Test
	fun `the trial judge judges a bare number and #N as the tools do`() {
		val legal = legalStates(setOf("set_route")).getValue("set_route")

		listOf("", "#").forEach { lead ->
			val short =
				legal.arguments.mapValues { (name, value) ->
					if (name == "train") lead + value.substringAfter('#') else value
				}
			assertThat(
				TrialJudge.judge("set_route", short, legal.snapshot, legal.table, legal.held, emptySet()).legal,
				name = "$short"
			).isTrue()
		}
	}

	@Test
	fun `an unknown name is refused with the known names and nothing is emitted`() {
		val results =
			listOf(
				call(SetRouteTool(holder, inputs), "train" to "9", "target" to "S1"),
				call(RerouteTool(holder, inputs), "train" to "9", "target" to "S1"),
				call(HoldTrainTool(holder, inputs), "train" to "9", "for_train" to "Train #5", "clear_of" to "S1"),
				call(ReleaseHoldTool(holder, inputs), "train" to "9"),
				call(ReleaseHoldTool(holder, inputs), "train" to "#9")
			)

		results.forEach {
			val error = it as ToolResult.Error
			assertThat(error.denial?.code).isEqualTo(DenialCode.UNKNOWN_TRAIN)
			assertThat(error.message).isEqualTo(
				"REFUSED (UNKNOWN_TRAIN, NEVER) — not a train name; copy the full name; try: Train #4, Train #5"
			)
		}
		assertThat(emitted).isEmpty()
	}

	@Test
	fun `an ambiguous number is refused and an unknown for_train is named as for_train`() {
		val twins = inputsWith("Train #4", "Shunter #4")

		val ambiguous = listOf("4", "#4").map { call(ReleaseHoldTool(holder, twins), "train" to it) as ToolResult.Error }
		val forTrain =
			call(HoldTrainTool(holder, inputs), "train" to "4", "for_train" to "Tram", "clear_of" to "S1")
				as ToolResult.Error

		ambiguous.forEach {
			assertThat(it.message).isEqualTo(
				"REFUSED (UNKNOWN_TRAIN, NEVER) — not a train name; copy the full name; try: Train #4, Shunter #4"
			)
		}
		assertThat(forTrain.message).isEqualTo(
			"REFUSED (UNKNOWN_TRAIN, NEVER) — for_train: not a train name; copy the full name; try: Train #4, Train #5"
		)
		assertThat(emitted).isEmpty()
	}

	@Test
	fun `the canonical name of an accepted bare number is what the outcome line names`() {
		call(ReleaseHoldTool(holder, inputs), "train" to "5")

		assertThat(emitted).containsExactly(HighLevelCommand.ReleaseHold("Train #5"))
	}

	private val emitted = mutableListOf<HighLevelCommand>()
	private val holder = SinkHolder(maxActionsPerTick = 10).also { it.commandSink = { command -> emitted.add(command) } }
	private val inputs = inputsWith("Train #4", "Train #5")

	private fun inputsWith(vararg queued: String): V2ToolInputs {
		val snapshot =
			DispatchLoopSnapshot.EMPTY.copy(
				queuedTrains = queued.map { QueuedTrainObservation(it, "B", "A") }
			)
		return V2ToolInputs(RouteTable.EMPTY, { snapshot })
	}

	private fun call(
		tool: DomainTool,
		vararg args: Pair<String, String>
	): ToolResult = runBlocking { tool.execute(mapOf(*args)) }

	/** The commands [tool] emits for [arguments] on the state of [legal]. */
	private fun emitted(
		tool: String,
		legal: Legal,
		arguments: Map<String, String>
	): List<HighLevelCommand> {
		val commands = mutableListOf<HighLevelCommand>()
		val sink = SinkHolder(maxActionsPerTick = 10).also { it.commandSink = { command -> commands.add(command) } }
		val inputs = V2ToolInputs(legal.table, { legal.snapshot })
		val domainTool =
			when (tool) {
				"set_route" -> SetRouteTool(sink, inputs)
				"reroute" -> RerouteTool(sink, inputs)
				"hold_train" -> HoldTrainTool(sink, inputs)
				else -> ReleaseHoldTool(sink, inputs)
			}
		runBlocking { domainTool.execute(arguments) }
		return commands
	}

	/**
	 * The first state of the Praha low-traffic corpus run (the one station with a legal `reroute`) where each of
	 * [tools] has a legal call, and that call.
	 */
	private fun legalStates(tools: Set<String>): Map<String, Legal> {
		val network = TrialNetwork.PRAHA_LOW_TRAFFIC
		val found = mutableMapOf<String, Legal>()
		for (seed in network.corpusSeeds) {
			lateinit var run: V2TrialRun
			val script =
				lazy {
					CorpusScript(run, network.holdEvery, network.admitCap, network.learnVia, network.routeHeldTrain)
				}
			run =
				V2TrialRun(
					V2TrialCorpus.PRAHA_HORIZON_SECONDS,
					object : ModelBackend {
						override fun chat(turn: ChatTurn): String = script.value.chat(turn)
					},
					network = network,
					trafficSeed = seed
				)
			run.onCycle = { _, _ ->
				val snapshot = run.snapshot()
				val held = run.heldTrains()
				val missing = tools - found.keys
				if (missing.isNotEmpty()) {
					TrialJudge
						.legalCallsAt(snapshot, run.routeTable, held, emptySet())
						.filter { (tool, _) -> tool in missing }
						.distinctBy { it.first }
						.take(missing.size)
						.forEach { (tool, arguments) -> found.putIfAbsent(tool, Legal(snapshot, run.routeTable, held, arguments)) }
				}
			}
			run.use { it.start() }
			if (found.keys.containsAll(tools)) break
		}
		return found
	}
}
