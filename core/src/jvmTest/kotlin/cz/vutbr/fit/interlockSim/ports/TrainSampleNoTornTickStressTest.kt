/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.wireSynchronousDispatcher
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.DispatchLoopReaderThread
import cz.vutbr.fit.interlockSim.testutil.DispatchLoopReaderThread.Companion.HANDSHAKE_EVERY
import cz.vutbr.fit.interlockSim.testutil.DispatchLoopReaderThread.Companion.HANDSHAKE_TIMEOUT_SECONDS
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.PlanningSnapshotLiveComparator
import cz.vutbr.fit.interlockSim.testutil.TrainSampleOracle
import cz.vutbr.fit.interlockSim.testutil.runSampled
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.component.get
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Issue #1472 (Goal 9B SP4.6, #1467 spec "Named tests"): a reader on another thread reads the train
 * sample during a Praha run and never sees a value that is not the one the simulation thread
 * published for that tick.
 *
 * The tick stamp is [DispatchLoopSnapshot.tick]. Checking "the
 * same stamp for all trains" would be trivially true with one published reference, so each
 * off-thread read is checked against a simulation-thread recorder keyed by tick instead:
 *
 * - **Recorder** (simulation thread): a control-step listener wrapped by
 *   [PlanningSnapshotLiveComparator], installed after [wireSynchronousDispatcher], so under spec rule
 *   P3 the comparator runs first after the publication and compares each reading with the live train
 *   ([TrainSampleOracle]); the recorder then keeps, per tick, the published train-sample reference
 *   and a structural copy.
 * - **Reader** (its own thread): reads [ShuntingLoop.latestDispatchLoopSnapshot] in a tight loop
 *   while the simulation thread integrates train physics, and keeps every read that differs from
 *   the one before (another tick, or another reference within the same tick).
 * - **After the run:** every kept read with tick N must be the recorded reference of tick N and
 *   equal its copy; reads of tick 0 must be empty; every recorded reference must still equal its
 *   copy, so the published value did not change after publication.
 *
 * No wall-clock assertion: on every [HANDSHAKE_EVERY]th tick the recorder waits — bounded by
 * [HANDSHAKE_TIMEOUT_SECONDS] — until the reader has seen that tick, which guarantees that the reader
 * reads during the run rather than only before or after it. A missed handshake only weakens the
 * coverage, and the coverage is asserted by count ([MIN_TICKS_READ_WITH_TRAINS]), not by time.
 * Mismatches are collected and asserted after the run: a throw inside the listener would end the run
 * (`MainProcessFailureRunEndTest`).
 */
@Tag("integration-test")
class TrainSampleNoTornTickStressTest : KoinTestBase() {
	private class Recorded(
		val reference: List<TrainPositionReading>,
		val copy: List<TrainPositionReading>
	)

	private class Read(
		val tick: Long,
		val sample: List<TrainPositionReading>
	)

	/** Everything the reader thread touches; [reads] is safe to read only after [stopAndJoin]. */
	private class ReaderProbe(
		loop: ShuntingLoop
	) : DispatchLoopReaderThread(loop, "train-sample-reader") {
		private val collected = ArrayList<Read>()
		private var lastTick = -1L
		private var lastSample: List<TrainPositionReading>? = null

		val reads: List<Read> get() = collected

		override fun onRead(published: DispatchLoopSnapshot) {
			val sample = published.snapshot.trainPositions
			if (published.tick != lastTick || sample !== lastSample) {
				collected += Read(published.tick, sample)
				lastTick = published.tick
				lastSample = sample
			}
		}
	}

	@Test
	fun offThreadReadsOfThePrahaTrainSampleAreAlwaysTheSampleOfTheirTick() = proveOffThreadReadsAreTheSampleOfTheirTick()

	/** More thread interleavings of the same proof, for `:core:heavyTest` (Issue #1821). */
	@Tag("heavy-test")
	@RepeatedTest(5)
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun offThreadReadsOfThePrahaTrainSampleAreAlwaysTheSampleOfTheirTickRepeated() =
		proveOffThreadReadsAreTheSampleOfTheirTick()

	/** One whole proof run: it asserts its own coverage, so a single run is a complete proof. */
	private fun proveOffThreadReadsAreTheSampleOfTheirTick() {
		val (ctx, loop) = newPrahaLoop()
		val recorded = ConcurrentHashMap<Long, Recorded>()
		val comparator = PlanningSnapshotLiveComparator(ctx, loop)
		val reader = ReaderProbe(loop)
		installRecorder(loop, comparator, reader, recorded)
		ctx.setMainProcess(loop)

		reader.start()
		try {
			runSampled(ctx) { }
		} finally {
			reader.stopAndJoin()
		}

		assertThat(reader.isAlive, name = "reader thread still running").isFalse()
		assertThat(reader.failure, name = "reader thread failure").isNull()
		assertThat(comparator.mismatches, name = "published snapshot vs live mismatches").isEmpty()
		assertThat(comparator.comparedTrainReadings, name = "compared train samples").isGreaterThan(0)

		val tornReads = reader.reads.mapNotNull { readProblem(it, recorded) }
		assertThat(tornReads, name = "off-thread reads not equal to their tick's sample").isEmpty()
		assertThat(ticksChangedAfterPublication(recorded), name = "ticks whose published sample changed later").isEmpty()
		assertThat(distinctTicksReadWithTrains(reader.reads), name = "distinct ticks read off-thread with trains")
			.isGreaterThanOrEqualTo(MIN_TICKS_READ_WITH_TRAINS)
	}

	private fun newPrahaLoop(): Pair<DefaultSimulationContext, ShuntingLoop> {
		val ctx: DefaultSimulationContext =
			CommonTestFixtures.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, get()).tracked()
		ctx.getInOuts() // initialize dynamic wrappers
		val loop =
			ShuntingLoop(
				ctx,
				END_TIME,
				maxConcurrentTrains = TRAINS,
				seed = SEED,
				maxTrains = TRAINS,
				switchLegalPairsOnly = true
			)
		wireSynchronousDispatcher(ctx, loop)
		return ctx to loop
	}

	/**
	 * Records, per tick on the simulation thread, the published sample reference and a structural
	 * copy; the copy is taken at publication time so a later mutation of the reference shows.
	 */
	private fun installRecorder(
		loop: ShuntingLoop,
		comparator: PlanningSnapshotLiveComparator,
		probe: ReaderProbe,
		recorded: MutableMap<Long, Recorded>
	) {
		val dispatcherStep = checkNotNull(loop.controlStepListener)
		loop.controlStepListener =
			comparator.wrap(
				ControlStepListener {
					val published = loop.latestDispatchLoopSnapshot()
					val sample = published.snapshot.trainPositions
					recorded[published.tick] = Recorded(sample, sample.map { it.copy() })
					if (published.tick % HANDSHAKE_EVERY == 0L) probe.awaitTick(published.tick)
					dispatcherStep.onControlStep()
				}
			)
	}

	/** Describes why [read] is not the sample of its tick, or returns `null`; never throws. */
	private fun readProblem(
		read: Read,
		recorded: Map<Long, Recorded>
	): String? {
		if (read.tick == 0L) {
			return read.sample.takeIf { it.isNotEmpty() }?.let { "tick 0 read carries trains $it" }
		}
		val expected = recorded[read.tick]
		return when {
			expected == null -> "tick ${read.tick} read, but the simulation thread recorded no such tick"
			read.sample !== expected.reference -> "tick ${read.tick}: read a sample that is not the published one"
			read.sample != expected.copy -> "tick ${read.tick}: read ${read.sample} != recorded ${expected.copy}"
			else -> null
		}
	}

	private fun ticksChangedAfterPublication(recorded: Map<Long, Recorded>): List<Long> =
		recorded.filterValues { it.reference != it.copy }.keys.sorted()

	private fun distinctTicksReadWithTrains(reads: List<Read>): Int =
		reads
			.filter { it.tick > 0L && it.sample.isNotEmpty() }
			.map { it.tick }
			.toSet()
			.size

	private companion object {
		const val END_TIME: Long = 600L
		const val SEED: Long = 1472L
		const val TRAINS = 6
		const val MIN_TICKS_READ_WITH_TRAINS = 10
	}
}
