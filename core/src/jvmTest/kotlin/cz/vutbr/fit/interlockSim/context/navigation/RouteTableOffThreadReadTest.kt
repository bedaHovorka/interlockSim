/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP4.5 (#1471): the route table is read on another thread while the simulation runs.
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.sim.MultiTrainLoop
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.junit.jupiter.api.Tag
import org.koin.core.component.get
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test

/**
 * The route table of Issue #1471 is safe off the simulation thread: built on the simulation (test)
 * thread before the run and held in a `val`, it is read in full by a second thread, again and again,
 * while a two-train Praha `MultiTrainLoop` runs (the `PrahaBoundedRouteSearchTest` scenario). Every
 * read equals the table, and the table equals what the navigator answers on the simulation thread
 * in the middle of the run.
 *
 * What it proves: no reader sees the table change during the run, and the table is published through
 * the happens-before edge of `Thread.start`; for a value-only table that meets the AC. It does not
 * test unsafe publication more broadly (no racy hand-off is attempted). The "mid-run" oracle is taken
 * at the first `reservePath` call, not at a later point of the run.
 */
@Tag("integration-test")
class RouteTableOffThreadReadTest : CommonKoinTestBase() {
	private companion object {
		const val END_TIME: Long = 600L
		const val TRAIN_LENGTH: Double = 40.0
		const val SECOND_TRAIN_IN_TIME: Double = 2.0
		const val ENTRY = "N-Lib-1"
		const val EXIT = "S-Vin-1"
		const val ENTRY_ATTEMPT_CAP: Int = 1000
		const val JOIN_MILLIS: Long = 10_000L
	}

	/** Computes, on its first `reservePath` call (simulation thread, mid-run), the navigator's answer. */
	private class OracleOnFirstReservation(
		private val delegate: PathReservationService,
		private val oracle: () -> Map<String, Map<RoutePair, List<List<String>>>>
	) : PathReservationService by delegate {
		var midRunAnswer: Map<String, Map<RoutePair, List<List<String>>>>? = null
			private set

		override fun reservePath(
			trainId: String,
			start: DynamicPathSeparator,
			target: DynamicPathSeparator,
			maxDepth: Int
		): PathReservationService.ReservationResult {
			if (midRunAnswer == null) midRunAnswer = oracle()
			return delegate.reservePath(trainId, start, target, maxDepth)
		}
	}

	@Test
	fun theTableReadOnAnotherThreadDuringTheRunEqualsTheSimulationThreadAnswer() {
		val ctx = CommonTestFixtures.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_XML, get()).tracked()
		ctx.getInOuts() // initialize dynamic wrappers
		// Built on this (the simulation) thread before the reader starts: Thread.start publishes it.
		val table = RouteTableBuilder.build(ctx)

		val oracle =
			OracleOnFirstReservation(ctx.getRoutingServices().getPathReservationService()) {
				RouteTableNavigatorOracle.navigatorAnswer(ctx)
			}
		val loop =
			MultiTrainLoop(
				ctx,
				endTime = END_TIME,
				trainSpecs =
					listOf(
						MultiTrainLoop.TrainSpec(ENTRY, EXIT, 0.0, TRAIN_LENGTH),
						MultiTrainLoop.TrainSpec(ENTRY, EXIT, SECOND_TRAIN_IN_TIME, TRAIN_LENGTH)
					),
				pathReservationService = oracle,
				maxEntryAttempts = ENTRY_ATTEMPT_CAP
			)
		ctx.setMainProcess(loop)

		val stop = AtomicBoolean(false)
		val running = AtomicBoolean(false)
		val failure = AtomicReference<Throwable?>(null)
		val mismatches = AtomicInteger()
		val readsDuringRun = AtomicInteger()
		val reader =
			Thread({
				try {
					while (!stop.get()) {
						val duringRun = running.get()
						if (RouteTableNavigatorOracle.readAll(table) != table) mismatches.incrementAndGet()
						if (duringRun) readsDuringRun.incrementAndGet()
					}
				} catch (e: Throwable) {
					failure.set(e)
				}
			}, "route-table-reader")
		reader.start()
		try {
			running.set(true)
			ctx.run()
		} finally {
			running.set(false)
			stop.set(true)
			reader.join(JOIN_MILLIS)
		}

		assertThat(reader.isAlive, name = "reader thread still alive after join").isFalse()
		assertThat(failure.get(), name = "reader thread failure").isNull()
		assertThat(readsDuringRun.get(), name = "full-table reads on the reader thread during the run").isGreaterThan(0)
		assertThat(mismatches.get(), name = "reads that differed from the table").isEqualTo(0)
		val midRun = oracle.midRunAnswer
		assertThat(midRun, name = "mid-run navigator answer").isNotNull()
		assertThat(
			RouteTableNavigatorOracle.answerOf(table),
			name = "table against the mid-run navigator answer"
		).isEqualTo(midRun)
		assertThat(loop.getEntryFailures(), name = "entry failures").isEmpty()
		assertThat(loop.getTrainsExited(), name = "trains exited").isEqualTo(2)
	}
}
