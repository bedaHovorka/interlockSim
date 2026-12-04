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

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.agents.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.bareDenial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * The same run replayed twice gives a byte-equal `denials[]` (#1463 Q6, TSE 8; Issue #1464), even though the
 * pre-check events arrive on the driver thread and the commit events on the simulation thread, so the two
 * stages interleave differently from one replay to the next.
 */
@DisplayName("denials[] is byte-equal across replays whatever the stage interleaving (Issue #1464)")
class DenialsReplayByteEqualTest {
	private val params =
		RunParameters(tickPeriodMs = 0L, historyN = 0, temperature = 0.0, maxActionsPerTick = 3, model = "", seed = null)

	private val commits: List<ActionOutcome> =
		listOf(
			DenialCode.ALL_PATHS_BLOCKED to 1L,
			DenialCode.ALL_PATHS_BLOCKED to 2L,
			DenialCode.ORIGIN_NOT_CONTIGUOUS to 2L,
			DenialCode.ALL_PATHS_BLOCKED to 4L
		).map { (code, tick) ->
			ActionOutcome(
				ActionPhase.APPLIED_THEN_FAILED,
				code.bareDenial(),
				AuthoredAction(ActionAuthor.LLM, "r", "RequestRoute", tick),
				ActionSubject("request_route", "T1", "S3", "S11")
			)
		}

	private val preChecks: List<ActionOutcome> =
		listOf(DenialCode.NO_FREE_PATH to 2L, DenialCode.NO_FREE_PATH to 3L, DenialCode.UNKNOWN_ENDPOINT to 4L)
			.map { (code, tick) ->
				ActionOutcome(
					ActionPhase.REJECTED_BY_VALIDATOR,
					code.bareDenial(),
					AuthoredAction(ActionAuthor.LLM, "tool_rejected", "request_route", tick),
					ActionSubject("request_route", "T1", "S3", "S11")
				)
			}

	private fun replay(arrival: List<ActionOutcome>): String {
		val recorder = DefaultDispatcherRunRecorder("replay", DispatcherArm.LLM_TOOL_CALLING, params)
		arrival.forEach(recorder::onActionOutcome)
		return Json.encodeToString(ListSerializer(DenialEvent.serializer()), recorder.snapshot().denials.orEmpty())
	}

	@Test
	fun `two interleavings of the same run give the same bytes`() {
		val commitsFirst = replay(commits + preChecks)
		val preChecksFirst = replay(preChecks + commits)
		val alternating = replay(commits.zip(preChecks).flatMap { listOf(it.second, it.first) } + commits.last())

		assertThat(preChecksFirst).isEqualTo(commitsFirst)
		assertThat(alternating).isEqualTo(commitsFirst)
		assertThat(commitsFirst, name = "not vacuous").isNotEqualTo("[]")
	}
}
