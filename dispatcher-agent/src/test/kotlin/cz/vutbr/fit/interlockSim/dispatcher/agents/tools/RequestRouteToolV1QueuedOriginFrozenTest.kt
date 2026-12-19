/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents.tools

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.loadNetworkContext
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Issue #1415, P21 final ruling: the queued train's entry InOut reaches the snapshot and the admission
 * rule, but the frozen V1 `request_route` tool answers exactly as it did at `goal-9B` 1ddaa1a4 (ADR §2.7
 * amendment: "#1415 does not change V1").
 *
 * On vyhybna (2 InOuts) and Červený Újezd (4 InOuts), for every possible queued train (every ordered
 * pair of distinct InOuts as entry and destination), every InOut and Signal origin, and two targets
 * per origin (the first Signal in name order that is not the origin, and the destination InOut
 * when the origin is a Signal; an InOut-to-InOut pair is the full-span refusal #1415 does not touch), the
 * [ToolResult] kind, its legacy rejection code, its typed denial code and its message are rendered one
 * row per call (messages numbered, each listed once) and compared with the golden file recorded on the base. A queued train is not in the
 * perception snapshot and owns no block input, so the rows exercise the full-span, destination and
 * origin checks (including `ambiguousEntryError`), which is the part #1415 touches.
 *
 * On a mismatch the actual table is written to `build/v1-queued-origin-actual.txt` for a diff.
 */
@DisplayName("request_route V1 answers for queued trains stay byte-equal to the base (Issue #1415)")
class RequestRouteToolV1QueuedOriginFrozenTest : DispatcherKoinTestBase() {
	private companion object {
		const val TRAIN = "Train #1"
		const val GOLDEN = "/request_route_v1_queued_origin_golden.txt"
	}

	private class Station(
		val label: String,
		val inOuts: List<String>,
		val signals: List<String>
	)

	private fun station(
		label: String,
		xml: String
	): Station =
		loadNetworkContext(xml).use { context ->
			Station(
				label = label,
				inOuts =
					context
						.getInOuts()
						.map { it.name }
						.filter { it.isNotBlank() }
						.sorted(),
				signals =
					context
						.cellsOfType<DynamicRailSemaphore>()
						.map { it.name }
						.filter { it.isNotBlank() }
						.distinct()
						.sorted()
			)
		}

	private fun sensorPort(queued: QueuedTrainObservation): DispatchLoopSensorPort =
		mockk<DispatchLoopSensorPort>(relaxed = true).also { port ->
			every { port.getQueuedTrains() } returns listOf(queued)
			every { port.snapshot() } returns
				DispatchLoopSnapshot(queuedTrains = listOf(queued), innerBlockInputs = emptyList(), outerBlockInputs = emptyList())
		}

	private fun perceptionPort(): NetworkPerceptionPort =
		mockk<NetworkPerceptionPort>(relaxed = true).also { port ->
			every { port.snapshot() } returns SimulationSnapshot.EMPTY
		}

	/** One call's answer: kind, legacy rejection code, typed denial code and the message text. */
	private data class Answer(
		val kind: String,
		val rejection: String,
		val denial: String,
		val text: String
	)

	private fun answerOf(result: ToolResult): Answer =
		when (result) {
			is ToolResult.Success -> Answer("Success", "-", "-", result.data.toString())
			is ToolResult.Error -> Answer("Error", "${result.rejection}", "${result.denial?.code}", result.message)
		}

	/**
	 * The table as text: one row per call naming its answer's message by number, then every distinct
	 * message once (most rows on Červený Újezd share one message).
	 */
	private fun render(rows: List<Pair<String, Answer>>): String {
		val messages = rows.map { it.second.text }.distinct()
		return buildString {
			for ((key, answer) in rows) {
				appendLine("$key|${answer.kind}|${answer.rejection}|${answer.denial}|#${messages.indexOf(answer.text)}")
			}
			messages.forEachIndexed { index, text -> appendLine("#$index $text") }
		}
	}

	private fun rows(station: Station): List<Pair<String, Answer>> {
		val endpoints = (station.inOuts + station.signals).toSet()
		return buildList {
			for (entry in station.inOuts) {
				for (destination in station.inOuts.filter { it != entry }) {
					val queued =
						QueuedTrainObservation(
							trainId = TRAIN,
							destinationInOutName = destination,
							entryInOutName = entry
						)
					val tool =
						RequestRouteTool(
							SinkHolder(),
							endpoints,
							perceptionPort(),
							sensorPort(queued),
							inOutNames = station.inOuts.toSet()
						)
					for (origin in station.inOuts + station.signals) {
						// An InOut-to-InOut pair is the full-span refusal, untouched by #1415: left out.
						val targets =
							listOfNotNull(
								destination.takeIf { origin !in station.inOuts },
								station.signals.firstOrNull { it != origin }
							)
						for (target in targets) {
							val result =
								runBlocking {
									tool.execute(
										mapOf("trainName" to TRAIN, "fromEndpointName" to origin, "toEndpointName" to target)
									)
								}
							add("${station.label}|$entry->$destination|$origin|$target" to answerOf(result))
						}
					}
				}
			}
		}
	}

	@Test
	@DisplayName("vyhybna and Červený Újezd queued-train answers equal the base answers")
	fun queuedTrainAnswersEqualTheBase() {
		val actual =
			render(
				rows(station("vyhybna", NetworkResources.VYHYBNA_XML)) +
					rows(station("cervenyUjezd", NetworkResources.CERVENY_UJEZD_XML))
			)
		val golden =
			checkNotNull(javaClass.getResource(GOLDEN)) { "missing golden $GOLDEN" }.readText()
		if (actual != golden) File("build/v1-queued-origin-actual.txt").writeText(actual)

		assertThat(actual.lines().size, "rows").isGreaterThan(1)
		assertThat(actual, "V1 request_route answers for queued trains").isEqualTo(golden)
	}
}
