/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1735): a recording that holds emergency commands replays to the recorded stream and outcome.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.EmergencyCycle
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.RecordedCommand
import cz.vutbr.fit.interlockSim.command.replay.ReplayComparator
import cz.vutbr.fit.interlockSim.command.replay.ReplayVerdict
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import org.junit.jupiter.api.Test

/**
 * The emergency record to replay roundtrip on the routed path (Issue #1735): a `shuntingLoop` run of the routed
 * pipeline, with an emergency cancel posted the way the V2 tool posts it (to the emergency queue, at the published tick
 * P, drained at D = P + 1), is recorded and replayed with no dispatcher thread and no routing thread. The replayed
 * command stream equals the recorded one command by command, post tick P included, and the railway outcome equals the
 * recorded one; a replay that leaves the emergency command out gives another railway outcome, so the command does
 * change the railway.
 */
class RoutedEmergencyRecordReplayTest : DispatcherKoinTestBase() {
	private val runs = RoutedReplayRuns()

	/**
	 * Posts one emergency cancel of each of the first [routes] live routes at one drain, once, right after it (so
	 * D = P + 1), the way the V2 tool posts it (to the emergency queue, at the published tick P). Distinct commands
	 * of one tick come from distinct live routes: the live tool always posts parentSeq 0 (Issue #1735).
	 */
	private fun emergencyHook(routes: Int = 1): (ShuntingLoop, EmergencyCommandQueue) -> Unit {
		var posted = false
		return { loop, queue ->
			val snapshot = loop.latestDispatchLoopSnapshot()
			val live = snapshot.snapshot.routes
			if (!posted && live.size >= routes) {
				posted = true
				val cycle = EmergencyCycle(cycleId = EMERGENCY_CYCLE_ID, observedTick = snapshot.tick, snapshotTick = snapshot.tick)
				live.take(routes).forEach { route ->
					queue.post(LowLevelCommand.EmergencyCancel(route.routeId, ActionAuthor.LLM, 0L), cycle)
				}
			}
		}
	}

	/**
	 * The commands of [recording] as text, train names replaced by their generation ordinal: the process-wide train
	 * counter names the trains of each run differently, so two runs are compared by ordinal.
	 */
	private fun CommandStreamRecording.stream(commands: List<RecordedCommand> = this.commands): List<String> =
		commands.map { command ->
			trains.withIndex().fold(command.toString()) { text, (index, train) ->
				text.replace(Regex(Regex.escape(train) + "(?!\\d)"), "train#${index + 1}")
			}
		}

	private fun emergencyOf(recording: CommandStreamRecording): List<RecordedCommand> =
		recording.commands.filter { it.isEmergency }

	@Test
	fun `a recorded emergency cancel replays to the recorded stream with its post tick and the same railway outcome`() {
		val recording = runs.record(emergencyHook = emergencyHook(1))
		val emergency = emergencyOf(recording)

		val (verdict, replayed) = runs.replayed(recording, withEmergencyChannel = true)

		assertThat(emergency, name = "recorded emergency commands").hasSize(1)
		val drainLag = emergency.single().drainTick - checkNotNull(emergency.single().emergencyPostedTick)
		assertThat(drainLag, name = "D - P").isEqualTo(1L)
		assertThat(recording.commands.size > emergency.size, name = "the routed batches are in the stream too").isTrue()
		assertThat(verdict, name = verdict.message).isInstanceOf(ReplayVerdict.Equal::class)
		assertThat(checkNotNull(replayed).stream(), name = "replayed stream, P included").isEqualTo(recording.stream())
	}

	@Test
	fun `a replay that leaves the emergency command out gives another railway outcome`() {
		val recording = runs.record(emergencyHook = emergencyHook(1))
		val withoutEmergency = recording.copy(commands = recording.commands.filter { it.emergencyPostedTick == null })

		val verdict = runs.replay(withoutEmergency)

		assertThat(emergencyOf(recording), name = "recorded emergency commands").hasSize(1)
		assertThat(verdict, name = "the emergency cancel changes the railway").isInstanceOf(ReplayVerdict.Different::class)
		// The comparison loses the omitted command's author counter on its own, so a verdict carried only by that
		// bookkeeping proves no railway difference; the physical sections must carry it.
		val difference = (verdict as? ReplayVerdict.Different)?.difference
		assertThat(difference?.section, name = "physical difference, not only the author counter")
			.isNotEqualTo(ReplayComparator.AUTHORS)
	}

	@Test
	fun `two emergency commands of one tick replay in their recorded seq order and post tick`() {
		val recording = runs.record(emergencyHook = emergencyHook(2))
		val emergency = emergencyOf(recording)

		val (verdict, replayed) = runs.replayed(recording, withEmergencyChannel = true)

		assertThat(emergency, name = "recorded emergency commands").hasSize(2)
		assertThat(emergency.map { it.emergencyPostedTick }.distinct(), name = "one post tick").hasSize(1)
		// Distinct routeIds make the two posts tell apart, so the stream comparison really detects reordered delivery.
		assertThat(emergency.map { it.command }.distinct(), name = "the two commands differ")
			.hasSize(2)
		assertThat(verdict, name = verdict.message).isInstanceOf(ReplayVerdict.Equal::class)
		assertThat(checkNotNull(replayed).stream(emergencyOf(replayed)), name = "replayed emergency commands")
			.isEqualTo(recording.stream(emergency))
		assertThat(replayed.stream(), name = "replayed stream").isEqualTo(recording.stream())
	}

	@Test
	fun `a replay arm without an emergency queue stops with NoEmergencyChannel`() {
		val recording = runs.record(emergencyHook = emergencyHook(1))

		val verdict = runs.replay(recording, withEmergencyChannel = false)

		assertThat(verdict, name = verdict.message).isInstanceOf(ReplayVerdict.Failed::class)
		assertThat(verdict.message).contains("emergency queue")
	}

	private companion object {
		/** A cycle id no dispatcher cycle of the run has. */
		const val EMERGENCY_CYCLE_ID = 1_000L
	}
}
