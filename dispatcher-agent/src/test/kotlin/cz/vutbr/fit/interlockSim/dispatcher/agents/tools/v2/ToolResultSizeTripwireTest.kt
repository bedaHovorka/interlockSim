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
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandOutcomeText
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptTokenEstimate
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.loadNetworkContext
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TimetableReading
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.junit.jupiter.api.Test

/**
 * The length of every V2 tool result and outcome line on the station with the longest names (Issue #1588; ADR
 * part 2 §2.3: a success at most about 25 tokens, a refusal at most about 35, at most three alternatives), measured
 * with [PromptTokenEstimate.of].
 *
 * The refusals are the translator's own: every `set_route` from every signal of `praha-hlavni-nadrazi-station.xml`
 * (the train standing there, with a held route) to every name of the station, with and without the longest route
 * key as `via`, and `cancel_route` and `renew_route` of an unknown id and of a route of an exited owner. Train name
 * `Train #9999`, route ids `R9999`. The maxima are pinned as a tripwire ([MAX_REFUSAL_TOKENS],
 * [MAX_OUTCOME_LINE_TOKENS]); the measured values are recorded in the #1588 PR 2 body. Both are interim limits
 * until the key alias of #1639 lands (ADR §2.3 ruling).
 */
class ToolResultSizeTripwireTest : DispatcherKoinTestBase() {
	private lateinit var table: RouteTable
	private lateinit var signals: List<String>
	private lateinit var names: List<String>
	private lateinit var longestKey: String

	private fun buildPraha() {
		loadNetworkContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML).use { context ->
			table = buildRouteTable(context)
		}
		val entries = table.routes.values.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
		signals = entries.map { it.fromName }.distinct()
		names =
			(
				entries.flatMap { listOfNotNull(it.fromName, it.toName, it.stationTrackName) + it.sectionIds } +
					table.throughRoutes.keys.flatMap { listOf(it.fromName, it.toName) }
			).distinct()
		longestKey = entries.mapNotNull { it.routeKey }.maxBy { it.length }
	}

	private fun snapshot(standingAt: String): DispatchLoopSnapshot {
		val perception =
			TrainPerceptionReading(
				trainId = TRAIN,
				signalAheadName = standingAt,
				signalAheadAspect = null,
				distanceToSignalAheadMetres = 0.0,
				currentSpeedLimitMps = 0.0,
				velocity = 0.0,
				acceleration = 0.0,
				totalDistance = 0.0,
				frontSectionName = "front",
				destinationInOutName =
					table.throughRoutes.keys
						.first()
						.toName,
				scheduledArrivalTime = 0.0,
				isDwelling = false
			)
		val held = RouteReading(ROUTE, TRAIN, standingAt, names.maxBy { it.length }, listOf("x"), entered = false)
		val exited = RouteReading(EXITED_ROUTE, "Train #9998", standingAt, standingAt, listOf("y"), entered = false)
		return DispatchLoopSnapshot(
			queuedTrains = listOf(QueuedTrainObservation("Train #9997", "A", "B")),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList(),
			tick = 7L,
			snapshot =
				SimulationSnapshot(
					simTime = 14.0,
					semaphores = emptyList(),
					blocks = emptyList(),
					trainPositions = emptyList(),
					timetables = listOf(TimetableReading(TRAIN, "A", perception.destinationInOutName, 0.0, 0.0)),
					trainPerceptions = listOf(perception),
					routes = listOf(held, exited)
				)
		)
	}

	private fun commands(): List<HighLevelCommand> =
		names.flatMap { target ->
			listOf(HighLevelCommand.SetRoute(TRAIN, target), HighLevelCommand.SetRoute(TRAIN, target, longestKey))
		} +
			listOf(
				HighLevelCommand.SetRoute("Train #9996", names.first()),
				HighLevelCommand.CancelRoute("R9990"),
				HighLevelCommand.RenewRoute("R9990"),
				HighLevelCommand.RenewRoute(EXITED_ROUTE)
			)

	@Test
	fun `every V2 result and outcome line stays within its measured maximum`() {
		buildPraha()
		val refusals = mutableListOf<Pair<HighLevelCommand, String>>()
		for (signal in signals) {
			val snapshot = snapshot(signal)
			for (command in commands()) {
				CommandTranslator.preCheck(snapshot, table, command)?.let {
					assertThat(it.denial.alternatives.size, name = "alternatives").isLessThanOrEqualTo(3)
					refusals += command to CommandOutcomeText.refusal(it.denial)
				}
			}
		}
		assertThat(refusals).isNotEmpty()
		val maxRefusal = refusals.maxBy { PromptTokenEstimate.of(it.second) }
		val maxLine =
			refusals.maxOf { (command, text) -> PromptTokenEstimate.of("${CommandOutcomeText.callOf(command)}: $text") }
		val granted =
			CommandOutcomeText.of(
				AppliedOutcome.CommandOutcome(
					"set_route($TRAIN, ${names.maxBy { it.length }}, via $longestKey)",
					applied = true,
					denial = null,
					routeId = ROUTE,
					id = CommandId(1L),
					tickIndex = 1L
				)
			)
		val successTokens = PromptTokenEstimate.of(ACCEPTED)
		println(
			"ToolResultSizeTripwireTest: success $successTokens, refusal ${PromptTokenEstimate.of(maxRefusal.second)} " +
				"(${maxRefusal.second}), outcome line $maxLine, granted line ${PromptTokenEstimate.of(granted)}, " +
				"longest route key '$longestKey', ${refusals.size} refusals"
		)

		assertThat(successTokens, name = "tool success").isLessThanOrEqualTo(SUCCESS_TOKENS)
		assertThat(PromptTokenEstimate.of(maxRefusal.second), name = "tool refusal").isLessThanOrEqualTo(MAX_REFUSAL_TOKENS)
		assertThat(maxLine, name = "outcome line").isLessThanOrEqualTo(MAX_OUTCOME_LINE_TOKENS)
	}

	private companion object {
		const val TRAIN = "Train #9999"
		const val ROUTE = "R9999"
		const val EXITED_ROUTE = "R9998"

		/** ADR part 2 §2.3: a success is at most about 25 tokens. */
		const val SUCCESS_TOKENS = 25

		/**
		 * The measured maximum of a tool refusal; a tripwire, see the #1588 PR 2 body. An interim limit until #1639
		 * lands the key alias and tightens it to the ADR §2.3 cap of 35 (agent-architect ruling, 2026-12-13).
		 */
		const val MAX_REFUSAL_TOKENS = 265

		/**
		 * The measured maximum of a refused outcome line, the call header included; a tripwire. An interim limit
		 * until #1639 lands the key alias and tightens it to the ADR §2.3 caps (granted line 40, refused line 50).
		 */
		const val MAX_OUTCOME_LINE_TOKENS = 347
	}
}
