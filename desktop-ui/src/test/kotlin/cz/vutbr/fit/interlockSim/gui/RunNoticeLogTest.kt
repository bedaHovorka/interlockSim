/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.all
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.each
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.prop
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.EmergencyCycle
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.RecordedCommand
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.sim.collision.CollisionWarning
import org.junit.jupiter.api.Test

/**
 * The run notices of the Warnings tab (Issue #1622): one entry per counted automatic that acted and per R9 latency
 * breach, at most [RunNoticeLog.LIST_BOUND] per kind, then one summary entry per kind with the count. Headless.
 */
class RunNoticeLogTest {
	private val log = RunNoticeLog()

	/** A command of the emergency channel of a dispatcher cycle: a breach when its D − N > 1. */
	private fun emergency(
		seq: Long,
		snapshotTick: Long,
		drainTick: Long
	): RecordedCommand =
		RecordedCommand.of(
			seq,
			CommandCommit(
				seq + 1,
				snapshotTick,
				snapshotTick,
				drainTick,
				LowLevelCommand.EmergencyCancel("R$seq", ActionAuthor.LLM, 0L),
				CommitResult.Done,
				emergencyPostedTick = drainTick - 1
			),
			HighLevelCommand.CancelRoute("R$seq", emergency = true)
		)

	/**
	 * A system hold: never a breach. O=N=9 with P=19 is not what a live run can stamp (a live system hold stamps
	 * O=N=P under the drain lock), but the observed tick is kept, so the case still pins the system-cycle exclusion.
	 */
	private val systemHold: RecordedCommand =
		RecordedCommand.of(
			99L,
			CommandCommit(
				EmergencyCycle.SYSTEM_CYCLE_ID,
				9L,
				9L,
				20L,
				LowLevelCommand.EmergencyHold("T1", ActionAuthor.EMERGENCY_SYSTEM, 0L),
				CommitResult.Done,
				emergencyPostedTick = 19L
			),
			null
		)

	/** A snapshot whose command stream holds [commands] and whose counted rows are [automatics]. */
	private fun snapshot(
		commands: List<RecordedCommand> = emptyList(),
		automatics: Map<CountedAutomatic, Long> = emptyMap()
	): DispatcherRunSnapshot {
		val recorder =
			DefaultDispatcherRunRecorder(
				runId = "notices",
				arm = DispatcherArm.LLM_TOOL_CALLING,
				params = RunParameters(0L, 0, 0.28, 3, "qwen2.5:7b-instruct", null)
			)
		if (commands.isNotEmpty()) {
			recorder.recordCommandStream(
				CommandStreamRecording(
					header = ReplayHeader.running(0L, "<network/>", 300.0),
					requestedEndTime = 600.0,
					trains = emptyList(),
					commands = commands,
					outcome = ReplayOutcome(emptyList(), emptyMap(), emptyList(), emptyMap())
				),
				undrainedCycles = 0L,
				refusedAtTranslation = emptySet()
			)
		}
		recorder.onCountedAutomatics(automatics)
		return recorder.finish(RunEndCause.NATURAL_COMPLETION)
	}

	@Test
	fun `an act becomes one WARNING entry naming the row, the author, the train and the time`() {
		val entry = log.act(CountedAutomatic.EXPIRY_WHOLE_HOLDING, "Train #1", 61.5)

		assertThat(entry).isNotNull().all {
			prop(CollisionWarning.RunNotice::text).isEqualTo("Expiry (whole holding) by EXPIRY: train Train #1")
			prop(CollisionWarning.RunNotice::trainId).isEqualTo("Train #1")
			prop(CollisionWarning.RunNotice::author).isEqualTo("EXPIRY")
			prop(CollisionWarning.RunNotice::time).isEqualTo(61.5)
			prop(CollisionWarning.RunNotice::severity).isEqualTo(CollisionWarning.Severity.WARNING)
		}
	}

	@Test
	fun `each row has its own label`() {
		val texts =
			CountedAutomatic.entries
				.filter { it.name.startsWith("EXPIRY") || it.name.startsWith("SWEEP") }
				.map { checkNotNull(log.act(it, "T", 1.0)).text }

		assertThat(texts).containsExactly(
			"Expiry (whole holding) by EXPIRY: train T",
			"Expiry (stalled tail) by EXPIRY: train T",
			"Expiry (on another train's request) by EXPIRY: train T",
			"Sweep (stale) by ORPHAN_SWEEP: train T",
			"Sweep (partial) by ORPHAN_SWEEP: train T",
			"Sweep (phantom) by ORPHAN_SWEEP: train T"
		)
	}

	@Test
	fun `21 acts of one row show 20 entries and, at run end, one summary with the count`() {
		val shown = (1..21).mapNotNull { log.act(CountedAutomatic.SWEEP_STALE, "T$it", it.toDouble()) }
		val end = log.runEnd(snapshot(automatics = mapOf(CountedAutomatic.SWEEP_STALE to 21L)), runEndTime = 600.0)

		assertThat(shown).hasSize(RunNoticeLog.LIST_BOUND.toInt())
		assertThat(end.map { it.text }).containsExactly("Sweep (stale): 21 acts, 20 listed")
		assertThat(end.single().time).isEqualTo(600.0)
	}

	@Test
	fun `the bound is per row`() {
		val shown =
			(1..20).mapNotNull { log.act(CountedAutomatic.SWEEP_STALE, "T$it", 1.0) } +
				listOfNotNull(log.act(CountedAutomatic.EXPIRY_OCCUPYING_TAIL, "T1", 2.0))

		assertThat(shown).hasSize(21)
		assertThat(log.runEnd(null, runEndTime = 10.0)).isEmpty()
	}

	@Test
	fun `with no snapshot the summary counts the acts the GUI saw`() {
		repeat(25) { log.act(CountedAutomatic.EXPIRY_ON_REQUEST, "T", 1.0) }

		assertThat(log.runEnd(null, runEndTime = 10.0).map { it.text })
			.containsExactly("Expiry (on another train's request): 25 acts, 20 listed")
	}

	@Test
	fun `21 acts the GUI saw still give a summary when the run record counts none`() {
		// A manual stop whose run-end hand-off timed out freezes no expiry count: the acts seen are a lower bound.
		repeat(21) { log.act(CountedAutomatic.EXPIRY_WHOLE_HOLDING, "T$it", it.toDouble()) }

		val end = log.runEnd(snapshot(automatics = mapOf(CountedAutomatic.EXPIRY_WHOLE_HOLDING to 0L)), runEndTime = 9.0)

		assertThat(end.map { it.text }).containsExactly("Expiry (whole holding): 21 acts, 20 listed")
	}

	@Test
	fun `each R9 breach is one entry, a system command and an in-time command none`() {
		val late = emergency(0L, snapshotTick = 3L, drainTick = 6L)
		val inTime = emergency(1L, snapshotTick = 6L, drainTick = 7L)
		val run = snapshot(listOf(late, inTime, systemHold))

		val end = log.runEnd(run, runEndTime = 600.0)

		assertThat(end.size.toLong(), name = "entries == emergencyLatencyBreaches").isEqualTo(run.emergencyLatencyBreaches)
		assertThat(end.single()).all {
			prop(CollisionWarning.RunNotice::text).isEqualTo("R9 latency breach by LLM: train –, tick 6 (snapshot 3, lag 3)")
			prop(CollisionWarning.RunNotice::time).isEqualTo(6 * ReplayHeader.CONTROL_STEP_SIM_SECONDS)
			prop(CollisionWarning.RunNotice::trainId).isNull()
			prop(CollisionWarning.RunNotice::author).isEqualTo("LLM")
		}
	}

	@Test
	fun `21 R9 breaches show 20 entries and one summary`() {
		val breaches = (0L until 21L).map { emergency(it, snapshotTick = it, drainTick = it + 2) }
		val run = snapshot(breaches)

		val end = log.runEnd(run, runEndTime = 600.0)

		assertThat(run.emergencyLatencyBreaches).isEqualTo(21L)
		assertThat(end).hasSize(21)
		assertThat(end.last().text).isEqualTo("R9 latency breach: 21 acts, 20 listed")
		assertThat(end.take(20)).each { it.prop(CollisionWarning.RunNotice::kind).isEqualTo(RunNoticeLog.R9_KIND) }
	}

	@Test
	fun `the R9 entries built before the hand-off equal the entries the run end lists`() {
		val late = emergency(0L, snapshotTick = 3L, drainTick = 6L)
		val run = snapshot((1L..21L).map { emergency(it, snapshotTick = it, drainTick = it + 2) } + late + systemHold)

		val built = RunNoticeLog.breachNotices(run, runEndTime = 600.0)

		assertThat(built).hasSize(21)
		assertThat(built).isEqualTo(RunNoticeLog().runEnd(run, runEndTime = 600.0))
		assertThat(log.runEnd(run, runEndTime = 600.0, breaches = built)).isEqualTo(built)
	}

	@Test
	fun `a run without the routing thread gives no R9 entry`() {
		assertThat(log.runEnd(snapshot(), runEndTime = 600.0)).isEmpty()
	}

	@Test
	fun `a new run starts every row from zero`() {
		repeat(20) { log.act(CountedAutomatic.SWEEP_PHANTOM, "T", 1.0) }
		log.reset()

		assertThat(log.act(CountedAutomatic.SWEEP_PHANTOM, "T", 1.0)).isNotNull()
	}
}
