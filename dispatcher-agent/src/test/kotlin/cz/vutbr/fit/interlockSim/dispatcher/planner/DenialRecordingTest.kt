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
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.bareDenial
import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialClass
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.DenialStage
import cz.vutbr.fit.interlockSim.ports.denial.GeometricReason
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * The run recorder counts every typed denial by code and class, keeps the schema-13 legacy views, and records
 * one `denials[]` event per denial (#1463 Q6; Issue #1464 PR-B, schema 19).
 */
@DisplayName("DefaultDispatcherRunRecorder records typed denials (Issue #1464)")
class DenialRecordingTest {
	private val params =
		RunParameters(tickPeriodMs = 0L, historyN = 0, temperature = 0.0, maxActionsPerTick = 3, model = "", seed = null)

	private fun recorder() = DefaultDispatcherRunRecorder("denials", DispatcherArm.LLM_TOOL_CALLING, params)

	private fun commit(
		denial: Denial,
		tick: Long = 1L,
		subject: ActionSubject = ActionSubject("request_route", "T1", "S3", "S11")
	): ActionOutcome =
		ActionOutcome(
			ActionPhase.APPLIED_THEN_FAILED,
			denial,
			AuthoredAction(ActionAuthor.LLM, "r", "RequestRoute", tick),
			subject
		)

	private fun preCheck(
		denial: Denial,
		tick: Long = 1L
	): ActionOutcome =
		ActionOutcome(
			ActionPhase.REJECTED_BY_VALIDATOR,
			denial,
			AuthoredAction(ActionAuthor.LLM, "tool_rejected", "request_route", tick),
			ActionSubject("request_route", "T2", "S1", "S9")
		)

	@Test
	fun `a commit code new in 1464 counts only in the typed keys`() {
		val recorder = recorder()

		recorder.onActionOutcome(commit(DenialCode.UNRESOLVED_TRAIN.bareDenial("Unknown train 'T1'")))

		val snapshot = recorder.snapshot()
		assertThat(snapshot.denialsByCode?.get("UNRESOLVED_TRAIN"), name = "denialsByCode").isEqualTo(1L)
		assertThat(snapshot.denialsByClass?.get("NEVER"), name = "denialsByClass").isEqualTo(1L)
		assertThat(snapshot.commitRefusalsByCode?.get("UNRESOLVED_TRAIN"), name = "commitRefusalsByCode").isEqualTo(1L)
		assertThat(snapshot.applyFailuresByCode.getValue("DROPPED_INVALID"), name = "legacy DROPPED_INVALID")
			.isEqualTo(0L)
		assertThat(snapshot.applyFailuresByCode.values.sum(), name = "legacy apply failures").isEqualTo(0L)
	}

	@Test
	fun `a legacy commit code counts in the legacy view too`() {
		val recorder = recorder()

		recorder.onActionOutcome(commit(DenialCode.ALL_PATHS_BLOCKED.bareDenial()))

		val snapshot = recorder.snapshot()
		assertThat(snapshot.applyFailuresByCode.getValue("ALL_PATHS_BLOCKED")).isEqualTo(1L)
		assertThat(snapshot.denialsByClass?.get(DenialClass.WAIT.name)).isEqualTo(1L)
		assertThat(snapshot.commitRefusalsByCode?.get("ALL_PATHS_BLOCKED")).isEqualTo(1L)
	}

	@Test
	fun `a pre-check denial counts as a rejection and not as a commit refusal`() {
		val recorder = recorder()

		recorder.onActionOutcome(preCheck(DenialCode.NO_FREE_PATH.bareDenial("all blocks owned")))

		val snapshot = recorder.snapshot()
		assertThat(snapshot.rejectionsByCode.getValue("NO_FREE_PATH")).isEqualTo(1L)
		assertThat(snapshot.denialsByCode?.get("NO_FREE_PATH")).isEqualTo(1L)
		assertThat(snapshot.commitRefusalsByCode?.values?.sum()).isEqualTo(0L)
	}

	@Test
	fun `a stale snapshot has its own key and stays out of the commit refusals`() {
		val recorder = recorder()

		recorder.onActionOutcome(commit(Denial.Stale(DenialCode.STALE_SNAPSHOT, "stale", n = 1L, d = 4L, k = 2)))
		recorder.onActionOutcome(commit(DenialCode.RELEASE_REFUSED.bareDenial("clears only when the train moves")))

		val snapshot = recorder.snapshot()
		assertThat(snapshot.staleRefusals, name = "staleRefusals").isEqualTo(1L)
		assertThat(snapshot.denialsByCode?.get("STALE_SNAPSHOT")).isEqualTo(1L)
		assertThat(snapshot.commitRefusalsByCode?.containsKey("STALE_SNAPSHOT"), name = "stale key").isEqualTo(false)
		assertThat(snapshot.commitRefusalsByCode?.containsKey("RELEASE_REFUSED"), name = "release key").isEqualTo(false)
		val stale = snapshot.denials!!.first { it.code == "STALE_SNAPSHOT" }
		assertThat(listOf(stale.n, stale.d, stale.repeat.toLong())).containsExactly(1L, 4L, 0L)
	}

	@Test
	fun `stale refusals are split by author with every author key present`() {
		val recorder = recorder()
		val stale = Denial.Stale(DenialCode.STALE_SNAPSHOT, "stale", n = 1L, d = 4L, k = 2)

		recorder.onActionOutcome(commit(stale))
		recorder.onActionOutcome(commit(stale, tick = 2L))
		recorder.onActionOutcome(
			ActionOutcome(
				ActionPhase.APPLIED_THEN_FAILED,
				stale,
				AuthoredAction(ActionAuthor.RULE_FALLBACK, "fallback", "ApproveTrain", 3L),
				ActionSubject("approve_train", "T3")
			)
		)
		recorder.onActionOutcome(commit(DenialCode.ALL_PATHS_BLOCKED.bareDenial()))

		val byAuthor = recorder.snapshot().staleRefusalsByAuthor
		assertThat(byAuthor?.keys?.toList(), name = "keys").isEqualTo(ActionAuthor.entries.map { it.name })
		assertThat(byAuthor?.get("LLM"), name = "LLM").isEqualTo(2L)
		assertThat(byAuthor?.get("RULE_FALLBACK"), name = "RULE_FALLBACK").isEqualTo(1L)
		assertThat(byAuthor?.values?.sum(), name = "total").isEqualTo(recorder.snapshot().staleRefusals)
	}

	/**
	 * Issue #1572 (ruling R37 Q3, schema 23): the refusals decided at translation (N) are a subset view by code and
	 * by author. Each stays counted in `denialsByCode`; a validator refusal and a stale refusal are not in it.
	 */
	@Test
	fun `refusals at translation are counted by code and by author as a subset of the denials`() {
		val recorder = recorder()
		val hold = DenialCode.HOLD_CONFLICTS_WITH_ROUTE.bareDenial("Cancel the route first")
		val atTranslation = preCheck(hold).copy(refusedAt = RefusalPoint.TRANSLATION)

		recorder.onActionOutcome(atTranslation)
		recorder.onActionOutcome(
			atTranslation.copy(authored = AuthoredAction(ActionAuthor.RULE_FALLBACK, "fallback", "ReservePath", 2L))
		)
		recorder.onActionOutcome(preCheck(hold))
		recorder.onActionOutcome(commit(Denial.Stale(DenialCode.STALE_SNAPSHOT, "stale", n = 1L, d = 4L, k = 2)))

		val snapshot = recorder.snapshot()
		val byCode = snapshot.translationRefusalsByCode
		assertThat(byCode?.keys?.toList(), name = "code keys").isEqualTo(DenialCode.entries.map { it.name })
		assertThat(byCode?.get("HOLD_CONFLICTS_WITH_ROUTE"), name = "by code").isEqualTo(2L)
		assertThat(byCode?.values?.sum(), name = "total by code").isEqualTo(2L)
		val byAuthor = snapshot.translationRefusalsByAuthor
		assertThat(byAuthor?.keys?.toList(), name = "author keys").isEqualTo(ActionAuthor.entries.map { it.name })
		assertThat(byAuthor?.get("LLM"), name = "LLM").isEqualTo(1L)
		assertThat(byAuthor?.get("RULE_FALLBACK"), name = "RULE_FALLBACK").isEqualTo(1L)
		assertThat(snapshot.denialsByCode?.get("HOLD_CONFLICTS_WITH_ROUTE"), name = "denialsByCode").isEqualTo(3L)
	}

	/**
	 * The run-JSON side of a dispatcher-authored release refusal (#1258): a `RELEASE_REFUSED` commit denial
	 * of a `cancel_route` is one `denials[]` event that carries the command and the cut point, and stays
	 * out of `commitRefusalsByCode`, so a refused release never moves `correct@1` (#1463 Q4). The schema
	 * fields are schema 19's, unchanged.
	 */
	@Test
	fun `a release refusal records one event at cancel_route and stays out of the commit refusals`() {
		val recorder = recorder()

		recorder.onActionOutcome(
			ActionOutcome(
				ActionPhase.APPLIED_THEN_FAILED,
				Denial.Plain(
					DenialCode.RELEASE_REFUSED,
					"Route release of 'T1' refused: clears only when the train moves",
					conflictAt = ConflictElement(ConflictKind.SWITCH, "swX")
				),
				AuthoredAction(ActionAuthor.LLM, "r", "ReleaseRoute", 1L),
				ActionSubject("cancel_route", "T1")
			)
		)

		val snapshot = recorder.snapshot()
		assertThat(snapshot.denialsByCode?.get("RELEASE_REFUSED"), name = "denials by code").isEqualTo(1L)
		assertThat(snapshot.denialsByClass?.get("WAIT"), name = "denials by class").isEqualTo(1L)
		assertThat(snapshot.commitRefusalsByCode?.containsKey("RELEASE_REFUSED"), name = "release key")
			.isEqualTo(false)
		assertThat(snapshot.commitRefusalsByCode?.values?.sum(), name = "commit refusals").isEqualTo(0L)
		val event = snapshot.denials!!.single()
		assertThat(event.seq, name = "first commit refusal").isEqualTo(0L)
		assertThat(event.copy(seq = null)).isEqualTo(
			DenialEvent(
				tick = 1L,
				seq = null,
				author = "LLM",
				trainId = "T1",
				command = "cancel_route",
				code = "RELEASE_REFUSED",
				denialClass = "WAIT",
				stage = "COMMIT",
				conflictKind = "SWITCH",
				conflictAt = "swX",
				blockedBy = emptyList(),
				repeat = 1
			)
		)
	}

	@Test
	fun `a geometric denial is keyed by its reason, an unclassified one as UNCLASSIFIED`() {
		val recorder = recorder()

		recorder.onActionOutcome(
			commit(
				Denial.Geometric(
					DenialCode.GEOMETRICALLY_IMPOSSIBLE,
					"rear-facing start",
					reason = GeometricReason.REAR_FACING_START,
					candidateIndex = 0,
					count = 1
				)
			)
		)
		recorder.onActionOutcome(commit(DenialCode.GEOMETRICALLY_IMPOSSIBLE.bareDenial("faces away")))

		val snapshot = recorder.snapshot()
		assertThat(snapshot.denialsByCodeAndDetail?.get("GEOMETRICALLY_IMPOSSIBLE/REAR_FACING_START")).isEqualTo(1L)
		assertThat(snapshot.denialsByCodeAndDetail?.get("GEOMETRICALLY_IMPOSSIBLE/UNCLASSIFIED")).isEqualTo(1L)
		assertThat(snapshot.denials!!.map { it.detail })
			.containsExactly("REAR_FACING_START", DefaultDispatcherRunRecorder.UNCLASSIFIED_DETAIL)
	}

	@Test
	fun `a denial event carries the command, the element, at most three blockers and its repeat`() {
		val recorder = recorder()
		val contention =
			Denial.Contention(
				DenialCode.ALL_PATHS_BLOCKED,
				"All paths blocked",
				blockedBy = listOf("T7", "T8", "T9", "T10"),
				conflictAt = ConflictElement(ConflictKind.SWITCH, "V3", "T7")
			)

		repeat(2) { recorder.onActionOutcome(commit(contention, tick = 5L)) }

		val events = recorder.snapshot().denials
		assertThat(events).isNotNull()
		val second = events!![1]
		assertThat(second.copy(seq = null)).isEqualTo(
			DenialEvent(
				tick = 5L,
				seq = null,
				author = "LLM",
				trainId = "T1",
				command = "request_route",
				from = "S3",
				to = "S11",
				code = "ALL_PATHS_BLOCKED",
				denialClass = "WAIT",
				stage = "COMMIT",
				conflictKind = "SWITCH",
				conflictAt = "V3",
				blockedBy = listOf("T7", "T8", "T9"),
				repeat = 2
			)
		)
		assertThat(events.map { it.seq }).containsExactly(0L, 1L)
	}

	/**
	 * TSE 1553-I1: every figure of the denial group is a count over ONE captured denial event list, so the
	 * cross-figure identities below hold by construction — mid-run and at finish. The test passes on the
	 * coherent non-raced path today; its job is to fail whichever figure is ever re-derived from a second
	 * source (a live counter, a second materialization), where the raced windows make the group disagree.
	 */
	@Test
	fun `every denial figure is a count over the one captured event list, mid-run and at finish`() {
		val recorder = recorder()

		recorder.onActionOutcome(commit(DenialCode.CONFLICT.bareDenial(), tick = 1L))
		recorder.onActionOutcome(
			commit(
				Denial.Geometric(
					DenialCode.GEOMETRICALLY_IMPOSSIBLE,
					"rear-facing start",
					reason = GeometricReason.REAR_FACING_START,
					candidateIndex = 0,
					count = 1
				),
				tick = 2L
			)
		)
		recorder.onActionOutcome(commit(DenialCode.GEOMETRICALLY_IMPOSSIBLE.bareDenial("faces away"), tick = 2L))
		recorder.onActionOutcome(commit(Denial.Stale(DenialCode.STALE_SNAPSHOT, "stale", n = 1L, d = 4L, k = 2)))
		recorder.onActionOutcome(preCheck(DenialCode.NO_FREE_PATH.bareDenial("all blocks owned"), tick = 3L))
		recorder.onActionOutcome(preCheck(DenialCode.UNKNOWN_ENDPOINT.bareDenial(), tick = 3L))

		assertDenialFigureGroupAgrees(recorder.snapshot(), "mid-run")

		recorder.onActionOutcome(commit(DenialCode.DROPPED_INVALID.bareDenial(), tick = 4L))
		recorder.onActionOutcome(preCheck(DenialCode.CAPACITY_FULL.bareDenial(), tick = 4L))

		assertDenialFigureGroupAgrees(recorder.finish(RunEndCause.NATURAL_COMPLETION), "finish")
	}

	@RepeatedTest(50)
	fun `a snapshot taken while more denials are recorded still agrees over its captured events`() {
		val recorder = recorder()
		val total = 32L
		val recorded = AtomicLong(0L)
		val recordingThread =
			Thread(
				{
					repeat(total.toInt()) { n ->
						recorder.onActionOutcome(commit(DenialCode.ALL_PATHS_BLOCKED.bareDenial(), tick = n + 1L))
						recorded.incrementAndGet()
					}
				},
				"denial-record"
			)
		recordingThread.start()
		while (recorded.get() < total) {
			assertDenialFigureGroupAgrees(recorder.snapshot(), "racing")
		}
		recordingThread.join(5_000L)
		assertThat(recordingThread.isAlive, name = "recorder thread finished").isEqualTo(false)
		assertDenialFigureGroupAgrees(recorder.finish(RunEndCause.NATURAL_COMPLETION), "raced finish")
	}

	private fun assertDenialFigureGroupAgrees(
		snapshot: DispatcherRunSnapshot,
		label: String
	) {
		val denials = snapshot.denials!!
		val notCommitRefusalNames = RunRecordJsonWriter.NOT_COMMIT_REFUSALS.map { it.name }.toSet()
		assertThat(snapshot.denialsByCode!!.values.sum(), name = "$label by-code sum")
			.isEqualTo(denials.size.toLong())
		assertThat(snapshot.denialsByClass!!.values.sum(), name = "$label by-class sum")
			.isEqualTo(denials.size.toLong())
		assertThat(
			snapshot.commitRefusalsByCode!!.values.sum(),
			name = "$label commit-refusal sum"
		).isEqualTo(denials.count { it.stage == DenialStage.COMMIT.name && it.code !in notCommitRefusalNames }.toLong())
		assertThat(snapshot.denialsByCodeAndDetail!!.values.sum(), name = "$label detail sum")
			.isEqualTo(denials.count { it.detail != null }.toLong())
		assertThat(snapshot.staleRefusals, name = "$label stale refusals")
			.isEqualTo(snapshot.denialsByCode.get(DenialCode.STALE_SNAPSHOT.name))
	}

	@Test
	fun `events are ordered by tick, then commit by seq, then pre-check by cycle and action index`() {
		val recorder = recorder()

		recorder.onActionOutcome(preCheck(DenialCode.UNKNOWN_ENDPOINT.bareDenial(), tick = 2L))
		recorder.onActionOutcome(commit(DenialCode.CONFLICT.bareDenial(), tick = 3L))
		recorder.onActionOutcome(preCheck(DenialCode.NO_FREE_PATH.bareDenial(), tick = 2L))
		recorder.onActionOutcome(commit(DenialCode.DROPPED_INVALID.bareDenial(), tick = 2L))

		val events = recorder.snapshot().denials!!
		assertThat(events.map { it.code })
			.containsExactly("DROPPED_INVALID", "UNKNOWN_ENDPOINT", "NO_FREE_PATH", "CONFLICT")
		assertThat(events.map { it.actionIndex }).containsExactly(null, 0L, 1L, null)
		assertThat(events.map { it.cycleId }).containsExactly(null, 2L, 2L, null)
	}
}
