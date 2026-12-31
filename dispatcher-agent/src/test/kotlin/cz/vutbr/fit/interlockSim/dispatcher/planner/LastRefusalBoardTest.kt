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
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.recordedAs
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.concurrent.thread

/** The last refusal per waiting train, as the dispatcher dock reads it (Issue #1937). */
@DisplayName("LastRefusalBoard (#1937)")
class LastRefusalBoardTest {
	private var view = viewAt(100.0, queued = listOf("Train #1"), standing = listOf("Train #2"))
	private val board = LastRefusalBoard().apply { attach { view } }

	private fun viewAt(
		simTime: Double,
		queued: List<String> = emptyList(),
		standing: List<String> = emptyList(),
		others: List<TrainPerceptionReading> = emptyList()
	): DispatchLoopSnapshot =
		DispatchLoopSnapshot.EMPTY.copy(
			queuedTrains = queued.map { QueuedTrainObservation(it, "B", "A") },
			snapshot = SimulationSnapshot.EMPTY.copy(simTime = simTime, trainPerceptions = standing.map { train(it) } + others)
		)

	private fun train(
		trainId: String,
		velocity: Double = 0.0,
		aspect: Signal = Signal.STOP,
		plannedStop: Boolean = false,
		signal: String = "zB"
	): TrainPerceptionReading =
		TrainPerceptionReading(
			trainId = trainId,
			signalAheadName = signal,
			signalAheadAspect = aspect,
			distanceToSignalAheadMetres = 1.0,
			currentSpeedLimitMps = 24.0,
			velocity = velocity,
			acceleration = 0.0,
			totalDistance = 0.0,
			frontSectionName = "kA",
			destinationInOutName = "B",
			scheduledArrivalTime = 0.0,
			isDwelling = velocity == 0.0, // as Train.isDwelling: true for every train that stands
			isStationDwelling = plannedStop
		)

	private fun outcome(
		trainId: String,
		denial: Denial?,
		command: String = "request_route",
		phase: ActionPhase = if (denial == null) ActionPhase.APPLIED else ActionPhase.REJECTED_BY_VALIDATOR
	): ActionOutcome =
		ActionOutcome(
			phase = phase,
			denial = denial,
			authored = AuthoredAction(ActionAuthor.LLM, "test", command, 1L),
			subject = ActionSubject(command, trainId)
		)

	private fun plain(code: DenialCode): Denial = Denial.Plain(code, "the reason of $code")

	private fun shown(): List<Pair<String, DenialCode?>> =
		checkNotNull(board.waitingTrains()).map { it.trainId to it.refusal?.denial?.code }

	@Test
	fun `a board that no run feeds knows no waiting trains`() {
		assertThat(LastRefusalBoard().waitingTrains()).isNull()
	}

	@Test
	fun `a waiting train without a request has no refusal`() {
		assertThat(shown()).containsExactly("Train #1" to null, "Train #2" to null)
	}

	@Test
	fun `a refused request shows for its train only, also under a short train name`() {
		board.onActionOutcome(outcome("2", plain(DenialCode.NO_FREE_PATH)))

		assertThat(shown()).containsExactly("Train #1" to null, "Train #2" to DenialCode.NO_FREE_PATH)
	}

	@Test
	fun `a later refusal replaces the earlier one`() {
		board.onActionOutcome(outcome("Train #2", plain(DenialCode.NO_FREE_PATH)))
		board.onActionOutcome(outcome("Train #2", plain(DenialCode.TARGET_NOT_NEXT_SECTION)))

		assertThat(shown().last()).isEqualTo("Train #2" to DenialCode.TARGET_NOT_NEXT_SECTION)
	}

	@Test
	fun `an applied approval or route clears the refusal, an applied hold does not`() {
		board.onActionOutcome(outcome("Train #1", plain(DenialCode.CAPACITY_FULL), "approve_train"))
		board.onActionOutcome(outcome("Train #2", plain(DenialCode.NO_FREE_PATH)))
		board.onActionOutcome(outcome("Train #2", null, "hold_train"))
		assertThat(shown()).containsExactly("Train #1" to DenialCode.CAPACITY_FULL, "Train #2" to DenialCode.NO_FREE_PATH)

		board.onActionOutcome(outcome("Train #1", null, "approve_train"))
		// The clear is keyed by the outcome's own train: another train's applied action must not clear this refusal.
		assertThat(shown()).containsExactly("Train #1" to null, "Train #2" to DenialCode.NO_FREE_PATH)

		board.onActionOutcome(outcome("Train #2", null, "set_route"))
		assertThat(shown()).containsExactly("Train #1" to null, "Train #2" to null)
	}

	@Test
	fun `the request set stays in step with the names recordedAs gives the train-naming requests`() {
		val recorded =
			listOf(
				HighLevelCommand.ApproveTrain("Train #1"),
				HighLevelCommand.ReservePath("Train #1", "zA", "zB"),
				HighLevelCommand.RequestRoute("Train #1", "zA", "zB"),
				HighLevelCommand.SetRoute("Train #1", "zB"),
				HighLevelCommand.Reroute("Train #1", "zB")
			).map { it.recordedAs()?.second?.command }
		assertThat(
			recorded.toSet(),
			name = "the names recordedAs gives the request commands"
		).isEqualTo(LastRefusalBoard.REQUESTS)
	}

	@Test
	fun `a refused release and an unknown train are not recorded`() {
		board.onActionOutcome(outcome("Train #2", plain(DenialCode.NO_ROUTE_HELD), "cancel_route"))
		board.onActionOutcome(outcome("Train #99", plain(DenialCode.UNKNOWN_TRAIN)))
		view = viewAt(100.0, queued = listOf("Train #99"), standing = listOf("Train #2"))

		assertThat(shown()).containsExactly("Train #99" to null, "Train #2" to null)
	}

	@Test
	fun `a refusal is gone after more than 60 simulated seconds`() {
		board.onActionOutcome(outcome("Train #2", plain(DenialCode.NO_FREE_PATH)))

		view = viewAt(160.0, standing = listOf("Train #2"))
		assertThat(shown().single().second).isEqualTo(DenialCode.NO_FREE_PATH)
		view = viewAt(160.5, standing = listOf("Train #2"))
		assertThat(shown().single().second).isNull()
	}

	@Test
	fun `a train that moves, has a clear signal or makes a planned stop does not wait`() {
		board.onActionOutcome(outcome("Train #2", plain(DenialCode.NO_FREE_PATH)))
		view =
			viewAt(
				101.0,
				others =
					listOf(
						train("Train #2", velocity = 5.0),
						train("Train #3", aspect = Signal.entries.first { it != Signal.STOP }),
						train("Train #4", plannedStop = true)
					)
			)

		assertThat(shown()).isEmpty()
	}

	@Test
	fun `a refusal does not come back at the next signal`() {
		board.onActionOutcome(outcome("Train #2", plain(DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET)))

		view = viewAt(130.0, others = listOf(train("Train #2", signal = "lB1")))

		assertThat(shown()).containsExactly("Train #2" to null)
	}

	@Test
	fun `a refusal in the entry queue does not come back at the entry signal`() {
		board.onActionOutcome(outcome("Train #1", plain(DenialCode.CAPACITY_FULL), "approve_train"))

		view = viewAt(130.0, standing = listOf("Train #1"))

		assertThat(shown()).containsExactly("Train #1" to null)
	}

	@Test
	fun `a write drops the refusals that are too old`() {
		board.onActionOutcome(outcome("Train #1", plain(DenialCode.CAPACITY_FULL), "approve_train"))
		view = viewAt(161.0, queued = listOf("Train #7"))

		board.onActionOutcome(outcome("Train #7", plain(DenialCode.CAPACITY_FULL), "approve_train"))

		assertThat(board.size).isEqualTo(1)
	}

	@Test
	fun `a repeated request in one step keeps the reason of the first one`() {
		board.onActionOutcome(outcome("Train #2", plain(DenialCode.NO_FREE_PATH)))
		board.onActionOutcome(outcome("Train #2", plain(DenialCode.DUPLICATE_ACTION_THIS_TICK)))

		assertThat(shown().last()).isEqualTo("Train #2" to DenialCode.NO_FREE_PATH)
	}

	@Test
	fun `two threads that write at once lose nothing`() {
		val names = (1..200).map { "Train #$it" }
		view = viewAt(100.0, queued = names)

		names
			.chunked(100)
			.map { part ->
				thread { part.forEach { board.onActionOutcome(outcome(it, plain(DenialCode.CAPACITY_FULL), "approve_train")) } }
			}.forEach { it.join() }

		assertThat(checkNotNull(board.waitingTrains()).count { it.refusal != null }).isEqualTo(200)
	}

	@Test
	fun `a write logs nothing`() {
		val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		root.addAppender(appender)
		try {
			board.onActionOutcome(outcome("Train #2", plain(DenialCode.NO_FREE_PATH)))
			board.onActionOutcome(outcome("", plain(DenialCode.BLANK_ARGUMENT)))
			board.onActionOutcome(outcome("Train #2", null))
		} finally {
			root.detachAppender(appender)
		}

		assertThat(appender.list.filter { it.threadName == Thread.currentThread().name }).isEmpty()
	}
}
