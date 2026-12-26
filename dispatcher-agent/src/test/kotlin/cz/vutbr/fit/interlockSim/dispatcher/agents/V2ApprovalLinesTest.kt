/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel
import cz.vutbr.fit.interlockSim.dispatcher.ApplyFailureCode
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPositionReading
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import org.junit.jupiter.api.Test

/**
 * The queued and active train lines of the V2 cycle message around an approval: at the active-train limit no approval
 * is asked for (Issue #1805), and a train whose approval the same message reports as applied is no longer queued
 * (Issue #1806). The V1 message stays as it was.
 */
class V2ApprovalLinesTest {
	private fun observation(
		active: Int,
		vararg queued: String
	) = DispatchObservation(
		snapshot =
			SimulationSnapshot.EMPTY.copy(
				trainPositions =
					List(active) {
						TrainPositionReading("Train #${it + 1}", 0.0, 0.0, 0.0, null)
					}
			),
		unapprovedTrains = queued.map { QueuedTrainObservation(it, "B", "A") }
	)

	private fun render(
		observation: DispatchObservation,
		vararg outcomes: AppliedOutcome,
		surface: ToolSurface = ToolSurface.V2
	): String {
		val channel = AppliedOutcomeChannel()
		outcomes.forEach(channel::publish)
		return CycleMessageRenderer(outcomeFeed = channel, stationCapacity = CAPACITY, toolSurface = surface)
			.render(observation, null)
	}

	private fun v2Approval(
		train: String,
		applied: Boolean = true,
		id: Long = 1L
	) = AppliedOutcome.CommandOutcome(
		call = checkNotNull(CommandOutcomeText.v2CallOf(HighLevelCommand.ApproveTrain(train))),
		applied = applied,
		denial = if (applied) null else Denial.Plain(DenialCode.CAPACITY_FULL, "station is full"),
		id = CommandId(id),
		tickIndex = 1L
	)

	@Test
	fun `below the limit the queued line asks for approve_train`() {
		val message = render(observation(3, "Train #9"))

		assertThat(message).contains("- Train #9 (queued) -> needs approve_train only")
		assertThat(message).contains("Reminder:")
	}

	@Test
	fun `at the limit no line of the message asks for approve_train`() {
		val message = render(observation(CAPACITY, "Train #9"))

		assertThat(message).contains("- Train #9 (queued) -> station full; it waits and needs no call this cycle.")
		assertThat(message).doesNotContain("approve_train")
		assertThat(message).doesNotContain("Reminder:")
	}

	@Test
	fun `an applied approval takes the train out of the queued list and counts it as active`() {
		listOf<AppliedOutcome>(
			v2Approval("Train #9"),
			AppliedOutcome.Approved("Train #9", admitted = true, id = CommandId(1L), tickIndex = 1L),
			AppliedOutcome.ParentOutcome(
				commandType = "approve_train",
				trainId = "Train #9",
				applied = true,
				denial = null,
				stillChanged = emptyList(),
				id = CommandId(1L),
				tickIndex = 1L,
				call = "approve_train(Train #9)"
			)
		).forEach { outcome ->
			val message = render(observation(1, "Train #9"), outcome)

			assertThat(message).contains("Active (approved) trains right now: 2 / 4")
			assertThat(message).contains("Queued (unapproved) trains: 0")
			assertThat(message).contains(
				"- Train #9 (active) -> just approved, it enters now; it needs no call this cycle."
			)
			assertThat(message).doesNotContain("(queued)")
			assertThat(message).doesNotContain("Reminder:")
		}
	}

	@Test
	fun `an approval that fills the station leaves no approval to ask for`() {
		val message = render(observation(3, "Train #9", "Train #10"), v2Approval("Train #9"))

		assertThat(message).contains("Active (approved) trains right now: 4 / 4")
		assertThat(message).contains("- Train #10 (queued) -> station full")
		assertThat(message).doesNotContain("needs approve_train")
		assertThat(message).doesNotContain("Reminder:")
	}

	@Test
	fun `a refused approval stays queued`() {
		val message =
			render(
				observation(1, "Train #9"),
				v2Approval("Train #9", applied = false),
				AppliedOutcome.Approved(
					"Train #9",
					admitted = false,
					reason = ApplyFailureCode.CAP_EXCEEDED_APPLY,
					id = CommandId(2L),
					tickIndex = 1L
				)
			)

		assertThat(message).contains("Active (approved) trains right now: 1 / 4")
		assertThat(message).contains("- Train #9 (queued) -> needs approve_train only")
	}

	@Test
	fun `an applied approval whose outcome line is cut is still counted`() {
		val others = (1L..60L).map { v2Approval("Train #${100 + it}", applied = false, id = it) }.toTypedArray()

		val message = render(observation(0, "Train #9"), *others, v2Approval("Train #9", id = 99L))

		assertThat(message).contains("more outcome lines not shown")
		assertThat(message).contains("- Train #9 (active) -> just approved")
	}

	@Test
	fun `the V1 message is not changed by the limit or by an applied approval`() {
		val message = render(observation(CAPACITY, "Train #9"), v2Approval("Train #9"), surface = ToolSurface.V1)

		assertThat(message).contains("- Train #9 (queued) -> needs approve_train only")
		assertThat(message).contains("Active (approved) trains right now: 4 / 4")
		assertThat(message).contains("Reminder:")
	}

	private companion object {
		const val CAPACITY = 4
	}
}
