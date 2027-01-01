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

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopCause
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopException
import cz.vutbr.fit.interlockSim.sim.StandstillDetails
import org.junit.jupiter.api.Test

/** The one sentence of a failed run (Issue #1957). Headless: pure formatting, no Swing. */
class RunFailureSentenceTest {
	/** The shape `errorStop` records: the wrapper around the error that carries [details]. */
	private fun errorStop(
		message: String,
		details: Any? = null
	): SimulationException = SimulationException(message, SimulationException(message, details), null)

	private fun standstill(details: StandstillDetails): String? =
		reasonOf(errorStop("Train #1: no route extension", details))

	private fun reasonOf(
		failure: SimulationException?,
		cause: RunEndCause = RunEndCause.TERMINATED_EARLY
	): String? = RunHealthText.of(null, cause, failure = failure, stopTime = 198.4).reason

	@Test
	fun `a standstill at a signal names the train, the signal, the wait and the time`() {
		assertThat(standstill(StandstillDetails("Train #1", "S1", 180, atEntry = false)))
			.isEqualTo("Run failed at 00:03:18.400: Train #1 waited 180 s at signal S1 and no route was set.")
	}

	@Test
	fun `a cycle names all its trains`() {
		val details =
			StandstillDetails("Train #1", "S1", 180, atEntry = false, cycle = listOf("Train #1", "Train #2", "Train #3"))

		assertThat(standstill(details)).isEqualTo(
			"Run failed at 00:03:18.400: Train #1, Train #2 and Train #3 wait for each other, and " +
				"Train #1 waited 180 s at signal S1 where no route was set."
		)
	}

	@Test
	fun `a standstill at an entry names the entry`() {
		assertThat(standstill(StandstillDetails("Train #2", "B", 180, atEntry = true)))
			.isEqualTo("Run failed at 00:03:18.400: Train #2 waited 180 s at entry B and no route was set.")
	}

	@Test
	fun `an unnamed signal is given by its position`() {
		assertThat(standstill(StandstillDetails("Train #1", "S_15_10", 180, atEntry = false))).isEqualTo(
			"Run failed at 00:03:18.400: Train #1 waited 180 s at the unnamed signal at column 15, row 10 " +
				"and no route was set."
		)
		assertThat(standstill(StandstillDetails("Train #1", "Dynamic[, signal=STOP]", 180, atEntry = false)))
			.isEqualTo("Run failed at 00:03:18.400: Train #1 waited 180 s at an unnamed signal and no route was set.")
	}

	@Test
	fun `a free route or a train ahead adds one clause`() {
		val base = StandstillDetails("Train #1", "S1", 180, atEntry = false)
		val start = "Run failed at 00:03:18.400: Train #1 waited 180 s at signal S1 and no route was set"

		assertThat(standstill(base.copy(routeFree = true, signalTrain = "Train #2")))
			.isEqualTo("$start, although a route was free.")
		assertThat(standstill(base.copy(freeRouteTrain = "Train #2")))
			.isEqualTo("$start, and a route was free for Train #2 ahead.")
		assertThat(standstill(base.copy(signalTrain = "Train #2")))
			.isEqualTo("$start, and Train #2 ahead stood at a signal at STOP with its route set.")
	}

	@Test
	fun `any other error shows its own cause with layout names`() {
		val message = "Train #1: no path from 'Dynamic[S1, signal=STOP]' to Dynamic[B]. Network is misconfigured."

		assertThat(reasonOf(errorStop(message))).isEqualTo(
			"Run failed at 00:03:18.400: Train #1: no path from 'S1' to B. Network is misconfigured."
		)
	}

	@Test
	fun `a train that only waits behind a cycle is not named as part of it`() {
		val details =
			StandstillDetails("Train #3", "S1", 180, atEntry = false, cycle = listOf("Train #1", "Train #2"))

		assertThat(standstill(details)).isEqualTo(
			"Run failed at 00:03:18.400: Train #1 and Train #2 wait for each other; " +
				"Train #3 waited behind them 180 s at signal S1 and no route was set."
		)
	}

	@Test
	fun `an own cause shows the position of a generated name and no blank name`() {
		assertThat(reasonOf(errorStop("no path from 'S_15_10' to 'Dynamic[, signal=STOP]'"))).isEqualTo(
			"Run failed at 00:03:18.400: no path from the unnamed signal at column 15, row 10 " +
				"to 'an unnamed signal'."
		)
		assertThat(reasonOf(errorStop("no path from origin InOut ''")))
			.isEqualTo("Run failed at 00:03:18.400: no path from origin an unnamed entry.")
	}

	@Test
	fun `an unnamed entry is named by what it is`() {
		assertThat(standstill(StandstillDetails("Train #1", "", 180, atEntry = true)))
			.isEqualTo("Run failed at 00:03:18.400: Train #1 waited 180 s at an unnamed entry and no route was set.")
	}

	@Test
	fun `a cycle and a free route compose in one sentence`() {
		val details =
			StandstillDetails("Train #1", "S1", 180, atEntry = false, cycle = listOf("Train #1", "Train #2"), routeFree = true)

		assertThat(standstill(details)).isEqualTo(
			"Run failed at 00:03:18.400: Train #1 and Train #2 wait for each other, and " +
				"Train #1 waited 180 s at signal S1 where no route was set, although a route was free."
		)
	}

	@Test
	fun `a name with HTML metacharacters survives the formatter`() {
		assertThat(standstill(StandstillDetails("Train #1", "<b>S1&", 180, atEntry = false)))
			.isEqualTo("Run failed at 00:03:18.400: Train #1 waited 180 s at signal <b>S1& and no route was set.")
	}

	@Test
	fun `a retry-cap message names the train once`() {
		assertThat(reasonOf(errorStop("Train Train #1: navigation reports no usable path from 'S1'")))
			.isEqualTo("Run failed at 00:03:18.400: Train #1: navigation reports no usable path from 'S1'.")
	}

	@Test
	fun `a failed process is named with its cause`() {
		val failure = ProcessFailedException(IllegalStateException("boom at Dynamic[S1, signal=STOP]"), "Train #1")

		assertThat(reasonOf(failure, RunEndCause.PROCESS_FAILED))
			.isEqualTo("Run failed at 00:03:18.400: the process Train #1 failed: boom at S1.")
	}

	@Test
	fun `a watchdog stop keeps its fixed line and has no sentence`() {
		WatchdogStopCause.entries.forEach { stop ->
			assertThat(reasonOf(WatchdogStopException.of(stop, 198.4)), name = stop.name).isNull()
		}
	}

	@Test
	fun `a watchdog stop nested in a wrapper or a process failure also has no sentence`() {
		val watchdog = WatchdogStopException.of(WatchdogStopCause.ENGINE_STALLED, 198.4)

		assertThat(reasonOf(SimulationException("stop", watchdog, null)), name = "nested in the wrapper").isNull()
		assertThat(
			reasonOf(ProcessFailedException(watchdog, "Train #1"), RunEndCause.PROCESS_FAILED),
			name = "nested in a process failure"
		).isNull()
	}

	@Test
	fun `a natural end and a manual stop show no reason`() {
		val failure = errorStop("boom")

		assertThat(reasonOf(failure, RunEndCause.NATURAL_COMPLETION)).isNull()
		assertThat(reasonOf(failure, RunEndCause.MANUAL_STOP)).isNull()
		assertThat(reasonOf(null, RunEndCause.NATURAL_COMPLETION)).isNull()
		assertThat(reasonOf(null, RunEndCause.MANUAL_STOP)).isNull()
	}
}
