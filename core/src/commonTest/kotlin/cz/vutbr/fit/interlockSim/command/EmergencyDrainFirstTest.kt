/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import kotlin.test.Test

/**
 * The drain order of #1484 (the #1450 ruling, ADR part 1 §4): the emergency queue is drained first, at every drain,
 * whatever the main queue holds. A stale main batch and an emergency command at the same D: the batch is refused
 * `STALE_SNAPSHOT`, the emergency command commits, first. The emergency commit carries P and the cycle's O and N;
 * a post with no cycle (`EMERGENCY_SYSTEM`) has O = N = P and the cycle id [EmergencyCycle.SYSTEM_CYCLE_ID].
 */
class EmergencyDrainFirstTest {
	private var published = 9L
	private val emergencyQueue = EmergencyCommandQueue { published }
	private val queue = LowLevelCommandQueue()
	private val order = mutableListOf<String>()
	private val drain =
		LowLevelDrain(
			queue,
			LowLevelCommandExecutor { command, _, _ ->
				order += "main ${command::class.simpleName}"
				CommitResult.Done
			},
			emergency =
				EmergencyChannel(emergencyQueue) { command, _ ->
					order += "emergency ${command::class.simpleName}"
					CommitResult.Done
				}
		)

	private val cancel = LowLevelCommand.EmergencyCancel("R1", ActionAuthor.LLM, 0L)

	@Test
	fun `an emergency command commits first and a stale main batch at the same D is refused after it`() {
		queue.post(LowLevelBatch(1L, 1L, 1L, listOf(LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L))))
		emergencyQueue.post(cancel, EmergencyCycle(2L, 8L, 8L))

		val commits = drain.drainAt(10L)

		assertThat(commits.map { it.command }).containsExactly(cancel, LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L))
		assertThat(order).containsExactly("emergency EmergencyCancel")
		assertThat(commits.last().result).isInstanceOf<CommitResult.Refused>()
		assertThat((commits.last().result as CommitResult.Refused).denial).isInstanceOf<Denial.Stale>()
		val emergency = commits.first()
		assertThat(listOf(emergency.cycleId, emergency.observedTick, emergency.snapshotTick, emergency.drainTick))
			.containsExactly(2L, 8L, 8L, 10L)
		assertThat(emergency.emergencyPostedTick).isEqualTo(9L)
		assertThat(commits.last().emergencyPostedTick, name = "a main command has no P").isNull()
	}

	@Test
	fun `the emergency queue is drained when the main queue is empty`() {
		emergencyQueue.post(LowLevelCommand.EmergencyHold("T1", ActionAuthor.EMERGENCY_SYSTEM, 0L))

		val commits = drain.drainAt(10L)

		assertThat(order).containsExactly("emergency EmergencyHold")
		val system = commits.single()
		assertThat(listOf(system.cycleId, system.observedTick, system.snapshotTick))
			.containsExactly(EmergencyCycle.SYSTEM_CYCLE_ID, 9L, 9L)
	}
}
