/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.trial

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.agents.NextHopOutcome
import cz.vutbr.fit.interlockSim.dispatcher.agents.V2SystemPrompt
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** The judge definitions of the V2 check (Issue #1630 review): a call is schema-valid only with typed arguments. */
@DisplayName("The V2 trial judge checks each argument's JSON type against the tool schema (Issue #1630)")
class TrialJudgeTest {
	private fun judge(
		tool: String,
		arguments: String
	): TrialJudge.Judged =
		TrialJudge.judge(
			tool,
			Json.parseToJsonElement(arguments).jsonObject,
			DispatchLoopSnapshot.EMPTY,
			RouteTable.EMPTY,
			emptySet(),
			emptySet()
		)

	@Test
	fun `a no_op whose reason is an object is not schema-valid`() {
		val judged = judge("no_op", """{"reason":{"why":"wait"}}""")

		assertThat(judged.schemaValid, name = "schema-valid").isFalse()
		assertThat(judged.legal, name = "legal").isFalse()
	}

	@Test
	fun `a cancel_route whose emergency is a number is not schema-valid`() {
		assertThat(judge("cancel_route", """{"route":"R1","emergency":123}""").schemaValid).isFalse()
	}

	@Test
	fun `a null argument is not schema-valid`() {
		assertThat(judge("set_route", """{"train":"Train #1","target":"w33","via":null}""").schemaValid).isFalse()
	}

	@Test
	fun `typed arguments of the schema are schema-valid`() {
		assertThat(judge("no_op", """{"reason":"wait"}""").schemaValid, name = "no_op").isTrue()
		assertThat(judge("no_op", """{}""").legal, name = "bare no_op legal").isTrue()
		assertThat(judge("cancel_route", """{"route":"R1","emergency":true}""").schemaValid, name = "cancel").isTrue()
	}

	@Test
	fun `a schema-invalid no_op after a WAIT denial does not count as corrected`() {
		val denied =
			TrialJudge.Judged(
				"set_route",
				mapOf("train" to "Train #@1", "target" to "w33"),
				inSurface = true,
				schemaValid = true,
				preCheckCode = null,
				legal = true,
				result = "Tool set_route returned: REFUSED (CONFLICT, WAIT) — the route is held."
			)
		val invalidNoOp = judge("no_op", """{"reason":{"why":"wait"}}""")
		val validNoOp = judge("no_op", """{"reason":"wait"}""")

		assertThat(TrialJudge.correctedAfterDenial(listOf(denied, invalidNoOp)), name = "invalid no_op").isEqualTo(false)
		assertThat(TrialJudge.correctedAfterDenial(listOf(denied, validNoOp)), name = "valid no_op").isEqualTo(true)
	}

	@Test
	fun `approve_train of a queued train is legal when the message asks for its approval`() {
		val message = "- Train #1 (queued) -> needs approve_train only — its first route is offered later."

		assertThat(approval(message).legal, name = "legal").isTrue()
		assertThat(approvalCalls(message), name = "legal calls").containsExactly(APPROVE)
		assertThat(approvalTools(message), name = "legal tools").contains("approve_train")
	}

	@Test
	fun `approve_train of a just approved train that the snapshot still queues is illegal`() {
		assertNotApprovable("- Train #1 (active) -> just approved, it enters now; it needs no call this cycle.")
	}

	@Test
	fun `approve_train at a full station is illegal`() {
		assertNotApprovable("- Train #1 (queued) -> station full; it waits and needs no call this cycle.")
	}

	@Test
	fun `a cycle message asks for an action with an approval row or a NEXT SECTION, in real and canonical names`() {
		listOf("Train #1", "Train #@1").forEach { train ->
			assertThat(
				TrialJudge.asksForAction("- $train (queued) -> needs approve_train only — its first route is offered later."),
				name = "$train queued"
			).isTrue()
			val next = V2SystemPrompt.nextHopClause(NextHopOutcome.Hop("S1", "w33"), via = null)
			assertThat(
				TrialJudge.asksForAction("- $train (active) -> exit via \"A\"; $next"),
				name = "$train NEXT SECTION"
			).isTrue()
		}
	}

	@Test
	fun `a cycle message whose trains need no call asks for no action`() {
		val message =
			"- Train #@1 (active) -> route already set — needs nothing this cycle.\n" +
				"- Train #@2 (active) -> just approved, it enters now; it needs no call this cycle.\n" +
				"- Train #@3 (queued) -> station full; it waits and needs no call this cycle."

		assertThat(TrialJudge.asksForAction(message)).isFalse()
	}

	private fun assertNotApprovable(message: String) {
		assertThat(approval(message).legal, name = "legal").isFalse()
		assertThat(approvalCalls(message), name = "legal calls").isEmpty()
		assertThat(approvalTools(message), name = "legal tools").doesNotContain("approve_train")
	}

	private fun approval(message: String): TrialJudge.Judged =
		TrialJudge.judge(
			APPROVE.first,
			APPROVE.second,
			QUEUED,
			RouteTable.EMPTY,
			emptySet(),
			TrialJudge.approvableIn(message)
		)

	private fun approvalCalls(message: String): List<Pair<String, Map<String, String>>> =
		TrialJudge
			.legalCallsAt(QUEUED, RouteTable.EMPTY, emptySet(), TrialJudge.approvableIn(message))
			.toList()

	private fun approvalTools(message: String): Set<String> =
		TrialJudge.legalToolsAt(QUEUED, RouteTable.EMPTY, emptySet(), TrialJudge.approvableIn(message))

	private companion object {
		val APPROVE = "approve_train" to mapOf("trainId" to "Train #1")
		val QUEUED =
			DispatchLoopSnapshot(
				queuedTrains = listOf(QueuedTrainObservation("Train #1", "B", "A")),
				innerBlockInputs = emptyList(),
				outerBlockInputs = emptyList()
			)
	}
}
