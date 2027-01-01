/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.acceptance

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.replay.RecordedCommand
import cz.vutbr.fit.interlockSim.dispatcher.acceptance.WiredRunFixtures.END_TIME
import cz.vutbr.fit.interlockSim.dispatcher.acceptance.WiredRunFixtures.cleanSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.acceptance.WiredRunFixtures.holdTrain
import cz.vutbr.fit.interlockSim.dispatcher.acceptance.WiredRunFixtures.renewal
import cz.vutbr.fit.interlockSim.dispatcher.acceptance.WiredRunFixtures.setRoute
import cz.vutbr.fit.interlockSim.dispatcher.acceptance.WiredRunFixtures.stream
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandStreamRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.LlmCircuitBreaker
import cz.vutbr.fit.interlockSim.dispatcher.planner.RailwayOutcome
import cz.vutbr.fit.interlockSim.dispatcher.sweep.SweepAxes
import cz.vutbr.fit.interlockSim.dispatcher.sweep.SweepGrid
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

@DisplayName("#1976 — the figures item 8 reads from a wired run JSON")
class WiredRunsReadTest {
	@TempDir
	lateinit var out: File

	private val grid = SweepGrid(endTimeSeconds = 600, repeat = 1, axes = SweepAxes(example = listOf("vyhybna")))

	private fun read(change: (DispatcherRunSnapshot) -> DispatcherRunSnapshot): AcceptanceRules.WiredRun {
		val runId = grid.expand().first().runId
		DefaultRunSnapshotStore(out.toPath()).write(change(cleanSnapshot(runId)))
		return WiredRuns.read(grid, out).single()
	}

	private fun read(
		commands: List<RecordedCommand>,
		capacity: Long = 2,
		trains: Int = 0,
		entered: Int = 0,
		exitTimes: List<Double> = emptyList()
	) = read(stream(commands, trains, entered, exitTimes), capacity)

	private fun read(
		record: CommandStreamRecord,
		capacity: Long
	) = read {
		it.copy(
			railwayOutcome = RailwayOutcome(endTime = END_TIME, capacityShownToDispatcher = capacity),
			commandStream = record
		)
	}

	@Test
	fun `a refused last command does not end the quiet time`() {
		// Tick 11 fires at 100 s, tick 51 at 500 s.
		val run = read(listOf(setRoute(11), setRoute(51, result = "ROUTE_CONFLICT")))

		assertThat(run.quietSeconds).isEqualTo(500.0)
	}

	@Test
	fun `a renewal does not end the quiet time`() {
		val run = read(listOf(setRoute(11), renewal(51)))

		assertThat(run.quietSeconds).isEqualTo(500.0)
	}

	@Test
	fun `a queued train below the capacity reports the seconds since the last command or exit`() {
		val run = read(listOf(setRoute(11)), trains = 3, entered = 2, exitTimes = listOf(400.0))

		assertThat(run.queuedTrainCouldEnter!!).isTrue()
		assertThat(run.queuedQuietSeconds).isEqualTo(200.0)
		assertThat(run.quietSeconds).isEqualTo(500.0)
	}

	@Test
	fun `a queued train at the capacity and a run with no queued train report no queued quiet time`() {
		val full = read(listOf(setRoute(11)), capacity = 1, trains = 2, entered = 1)
		assertThat(full.queuedTrainCouldEnter!!).isFalse()
		assertThat(full.queuedQuietSeconds).isNull()

		val none = read(listOf(setRoute(11)), trains = 1, entered = 1)
		assertThat(none.queuedTrainCouldEnter!!).isFalse()
		assertThat(none.queuedQuietSeconds).isNull()
	}

	@Test
	fun `only an accepted HoldTrain counts`() {
		assertThat(read(listOf(holdTrain(11))).holdTrainAccepted!!).isTrue()
		assertThat(read(listOf(holdTrain(11, result = "ROUTE_CONFLICT"))).holdTrainAccepted!!).isFalse()
	}

	@Test
	fun `the skipped offer streak and the breaker state are read, and a run without a stream is not measured`() {
		val run =
			read {
				it.copy(
					longestSkippedOfferStreakSimSeconds = 70.0,
					circuitBreakerState = LlmCircuitBreaker.State.OPEN
				)
			}

		assertThat(run.longestSkippedOfferStreakSimSeconds).isEqualTo(70.0)
		assertThat(run.circuitBreakerState).isEqualTo("OPEN")
		assertThat(run.holdTrainAccepted).isNull()
		assertThat(run.quietSeconds).isNull()
		assertThat(run.queuedTrainCouldEnter).isNull()
	}
}
