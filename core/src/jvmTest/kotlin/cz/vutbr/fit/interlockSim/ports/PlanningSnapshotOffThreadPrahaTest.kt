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
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.RouteTableBuilder
import cz.vutbr.fit.interlockSim.context.navigation.RouteTableNavigatorOracle
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.TrainJourneyEvent
import cz.vutbr.fit.interlockSim.sim.onTrainJourneyEvent
import cz.vutbr.fit.interlockSim.sim.wireSynchronousDispatcher
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.PlanningSnapshotLiveComparator
import cz.vutbr.fit.interlockSim.testutil.runSampled
import cz.vutbr.fit.interlockSim.util.Array2DMap
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.component.get
import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * Issue #1583 (Goal 9B SP4.8, clause 1 of the SP4 wired proof): a reader on another thread reads the
 * published planning snapshot ([ShuntingLoop.latestDispatchLoopSnapshot]) during a Praha run, and every
 * snapshot it reads equals, facet by facet and field by field, the simulation-thread reference of the
 * same tick stamp ([DispatchLoopSnapshot.tick]).
 *
 * The facets: switch position, lock and owner (#1468); route ownership and the signal-to-train view
 * (#1469); open contentions (#1470); the train sample (#1472); the stable names of track sections
 * (#1473; the switch names ride in the switch facet); the queued train's entry InOut (#1415); and the
 * route table (#1471), which is not part of the snapshot but is read by the same reader next to it.
 * The underlying snapshot's raw semaphore facet and its sim time are not among the wrapped SP4
 * facets, so nothing compares them off-thread.
 *
 * - **Simulation thread (reference):** a control-step listener, installed after
 *   [wireSynchronousDispatcher] and wrapped by [PlanningSnapshotLiveComparator], so under spec rule P3
 *   it is the first code after publication. The comparator checks the switches, routes, signal
 *   clearances, contentions and the train sample against live state; this listener checks the section
 *   names against the live blocks and the queue against a [TrainJourneyEvent] oracle, and then records,
 *   per tick, the published snapshot and a deep copy of its facets: the reference of that tick. Once
 *   per run it also takes the navigator's answer for the route table, on the simulation thread.
 * - **Reader (its own thread):** reads the published snapshot in a tight loop; on every new tick or new
 *   snapshot reference it takes its own deep copy of the facets, reads the whole route table and joins
 *   the read to the pending reads. A pending read pairs as soon as the simulation thread's record of
 *   its tick exists - the recorded-map lookup retries on every loop iteration, so the pairing is
 *   structural and not a matter of timing - and a paired read is compared during the run. Every read
 *   is compared again after the run.
 * - **After the run:** every kept read must be the published snapshot of its tick (same reference) and
 *   equal the recorded copy facet by facet; every recorded snapshot must still equal its copy, so a
 *   change of live state after publication left the published snapshot unchanged; the route table read
 *   off-thread equals the table, and the table equals the simulation-thread navigator answer.
 *
 * **The reader never waits on the simulation thread:** its loop has no lock and no handshake; it reads a
 * `@Volatile` reference and a lock-free [ConcurrentHashMap]. The test asserts it with the JVM's thread
 * statistics: the reader's blocked count and waited count do not grow while it reads. Only the
 * simulation thread waits: on every [HANDSHAKE_EVERY]th tick it waits, bounded by
 * [HANDSHAKE_TIMEOUT_SECONDS], until the reader has seen that tick, so that the reader reads during the
 * run (the pattern of [TrainSampleNoTornTickProof]). Coverage is asserted by count, not by time.
 *
 * Mismatches are collected and asserted after the run: a throw inside the listener would end the run
 * (`MainProcessFailureRunEndTest`).
 */
abstract class PlanningSnapshotOffThreadPrahaProof : KoinTestBase() {
	/** A deep value copy of the SP4 facets of one published snapshot. */
	private data class Facets(
		val switches: List<SwitchReading>,
		val routes: List<RouteReading>,
		val signalClearances: List<SignalClearanceReading>,
		val contentions: List<ContentionReading>,
		val trainPositions: List<TrainPositionReading>,
		val sections: List<BlockOccupancyReading>,
		val queuedTrains: List<QueuedTrainObservation>
	) {
		companion object {
			fun of(published: DispatchLoopSnapshot): Facets {
				val snapshot = published.snapshot
				return Facets(
					switches = snapshot.switches.map { it.copy() },
					routes =
						snapshot.routes.map {
							it.copy(sectionIds = it.sectionIds.toList(), innerPointNames = it.innerPointNames.toList())
						},
					signalClearances = snapshot.signalClearances.map { it.copy() },
					contentions = snapshot.contentions.map { it.copy() },
					trainPositions = snapshot.trainPositions.map { it.copy() },
					sections = snapshot.blocks.map { it.copy() },
					queuedTrains = published.queuedTrains.map { it.copy() }
				)
			}
		}
	}

	private class Recorded(
		val snapshot: SimulationSnapshot,
		val queuedTrains: List<QueuedTrainObservation>,
		val copy: Facets
	)

	private class Read(
		val tick: Long,
		val snapshot: SimulationSnapshot,
		val queuedTrains: List<QueuedTrainObservation>,
		val copy: Facets,
		val routeTableEqual: Boolean
	)

	/** Everything the reader thread touches; [reads] is safe to read only after [stopAndJoin]. */
	private class ReaderProbe(
		private val loop: ShuntingLoop,
		private val routeTable: RouteTable,
		private val recorded: Map<Long, Recorded>
	) {
		private val lastTickSeen = AtomicLong(-1L)
		private val done = AtomicBoolean(false)
		private val failureRef = AtomicReference<Throwable?>(null)
		private val collected = ArrayList<Read>()
		private val pending = ArrayList<Read>()
		private val inRun = ArrayList<String>()
		private val thread = Thread(::pump, "planning-snapshot-reader").apply { isDaemon = true }

		/** Blocked and waited counts of the reader thread, before and after its read loop. */
		@Volatile var waitCounts: Pair<Long, Long>? = null
			private set

		/** Reads compared with their reference during the run (paired with an already recorded reference). */
		@Volatile var comparedDuringRun: Int = 0
			private set

		val reads: List<Read> get() = collected
		val mismatchesDuringRun: List<String> get() = inRun
		val failure: Throwable? get() = failureRef.get()
		val isAlive: Boolean get() = thread.isAlive

		fun start() = thread.start()

		fun stopAndJoin() {
			done.set(true)
			thread.join(TimeUnit.SECONDS.toMillis(READER_JOIN_TIMEOUT_SECONDS))
		}

		/**
		 * Waits on the simulation thread until the reader has seen [tick], at most
		 * [HANDSHAKE_TIMEOUT_SECONDS]; only this side ever waits.
		 */
		fun awaitTick(tick: Long) {
			val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HANDSHAKE_TIMEOUT_SECONDS)
			while (lastTickSeen.get() < tick && System.nanoTime() < deadline && thread.isAlive && failureRef.get() == null) {
				LockSupport.parkNanos(HANDSHAKE_POLL_NANOS)
			}
		}

		private fun pump() {
			try {
				val before = ownWaitCounts()
				var lastTick = -1L
				var lastSnapshot: SimulationSnapshot? = null
				while (!done.get()) {
					val published = loop.latestDispatchLoopSnapshot()
					if (published.tick != lastTick || published.snapshot !== lastSnapshot) {
						val read = readOf(published)
						collected += read
						pending += read
						lastTick = published.tick
						lastSnapshot = published.snapshot
					}
					pairPendingDuringRun()
					lastTickSeen.set(published.tick)
					Thread.onSpinWait()
				}
				val after = ownWaitCounts()
				waitCounts = (after.first - before.first) to (after.second - before.second)
			} catch (t: Throwable) {
				failureRef.set(t)
			}
		}

		/** Builds the read of a newly published snapshot: its own deep facet copy plus its route-table read. */
		private fun readOf(published: DispatchLoopSnapshot): Read =
			Read(
				published.tick,
				published.snapshot,
				published.queuedTrains,
				Facets.of(published),
				RouteTableNavigatorOracle.readAll(routeTable) == routeTable
			)

		/**
		 * Pairs pendings whose reference has been recorded by now, and compares each pairing during the
		 * run: a read taken before the simulation thread recorded its tick stays pending and retries its
		 * lookup on every loop iteration, so a pairing no longer depends on the reader racing the
		 * recorder (Issue #1583 review). A pending never pairs twice; what is not paired here is still
		 * compared after the run.
		 */
		private fun pairPendingDuringRun() {
			val iterator = pending.iterator()
			while (iterator.hasNext()) {
				val read = iterator.next()
				val reference = recorded[read.tick]
				if (reference != null) {
					inRun += readProblems(read, reference)
					comparedDuringRun++
					iterator.remove()
				}
			}
		}

		private fun ownWaitCounts(): Pair<Long, Long> {
			val info = ManagementFactory.getThreadMXBean().getThreadInfo(Thread.currentThread().threadId())
			return info.blockedCount to info.waitedCount
		}
	}

	/** One Praha proof rig: the context under test, the run machinery, the reader and the recorder. */
	private data class PrahaRun(
		val ctx: DefaultSimulationContext,
		val loop: ShuntingLoop,
		val routeTable: RouteTable,
		val recorded: ConcurrentHashMap<Long, Recorded>,
		val comparator: PlanningSnapshotLiveComparator,
		val reader: ReaderProbe,
		val recorder: Recorder
	)

	/** One whole proof run: it asserts its own coverage, so a single run is a complete proof. */
	protected fun proveOffThreadReadsEqualTheReferenceOfTheirTick() {
		val run = newPrahaRun()

		run.reader.start()
		try {
			runSampled(run.ctx) { }
		} finally {
			run.reader.stopAndJoin()
		}

		assertReaderThreadHealthy(run.reader)
		assertRunMismatches(run)
		assertSnapshotsMatchReferences(run.reader, run.recorded)
		assertRouteTableAgrees(run.reader, run.recorder, run.routeTable)

		assertCoverage(run.reader, run.recorder, run.comparator)
	}

	/** Builds the whole Praha rig on this thread; the route table is up before the reader thread starts. */
	private fun newPrahaRun(): PrahaRun {
		val ctx: DefaultSimulationContext =
			CommonTestFixtures.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, get()).tracked()
		ctx.getInOuts() // initialize dynamic wrappers
		// Built on this (the simulation) thread before the reader starts: Thread.start publishes it.
		val routeTable = RouteTableBuilder.build(ctx)
		val loop =
			ShuntingLoop(
				ctx,
				END_TIME,
				maxConcurrentTrains = MAX_CONCURRENT,
				seed = SEED,
				maxTrains = TRAINS,
				switchLegalPairsOnly = true
			)
		wireSynchronousDispatcher(ctx, loop)
		val recorded = ConcurrentHashMap<Long, Recorded>()
		val comparator = PlanningSnapshotLiveComparator(ctx, loop)
		val reader = ReaderProbe(loop, routeTable, recorded)
		val recorder = Recorder(ctx, loop, reader, recorded)
		loop.controlStepListener = comparator.wrap(recorder.wrap(checkNotNull(loop.controlStepListener)))
		ctx.setMainProcess(loop)
		warmUp(routeTable, recorded)
		return PrahaRun(ctx, loop, routeTable, recorded, comparator, reader, recorder)
	}

	/** The reader stopped cleanly, without a failure and without ever waiting on the simulation thread. */
	private fun assertReaderThreadHealthy(reader: ReaderProbe) {
		assertThat(reader.isAlive, name = "reader thread still running").isFalse()
		assertThat(reader.failure, name = "reader thread failure").isNull()
		assertThat(reader.waitCounts, name = "reader blocked and waited counts during its reads").isEqualTo(0L to 0L)
	}

	/** No side reported a mismatch while the run was live: the live comparator, the recorder, the reader. */
	private fun assertRunMismatches(run: PrahaRun) {
		assertThat(run.comparator.mismatches, name = "published snapshot vs live mismatches").isEmpty()
		assertThat(run.recorder.mismatches, name = "published sections and queue vs live mismatches").isEmpty()
		assertThat(run.reader.mismatchesDuringRun, name = "off-thread reads vs reference, during the run").isEmpty()
	}

	/** Every read equals the reference of its tick after the run, and no published snapshot changed later. */
	private fun assertSnapshotsMatchReferences(
		reader: ReaderProbe,
		recorded: Map<Long, Recorded>
	) {
		val afterRun = reader.reads.flatMap { read -> recorded[read.tick]?.let { readProblems(read, it) } ?: orphan(read) }
		assertThat(afterRun, name = "off-thread reads vs reference, after the run").isEmpty()
		assertThat(changedAfterPublication(recorded), name = "ticks whose published snapshot changed later").isEmpty()
	}

	/** The table read off-thread equals the table, and the table equals the simulation-thread answer. */
	private fun assertRouteTableAgrees(
		reader: ReaderProbe,
		recorder: Recorder,
		routeTable: RouteTable
	) {
		assertThat(reader.reads.count { !it.routeTableEqual }, name = "off-thread route-table reads not equal").isEqualTo(0)
		assertThat(recorder.navigatorAnswer, name = "simulation-thread navigator answer").isNotNull()
		assertThat(RouteTableNavigatorOracle.answerOf(routeTable), name = "route table vs simulation-thread answer")
			.isEqualTo(recorder.navigatorAnswer)
	}

	/**
	 * Loads, on this thread before the reader starts, the classes the reader's loop touches, so that no
	 * first-use class loading can block the reader on a lock the simulation thread holds. The facet
	 * value classes themselves are loaded by the snapshot capture on the simulation thread - the
	 * capture materializes each facet element before its tick is published - so the reader's first read
	 * cannot be those classes' first use; this pass exercises the reader-side machinery: the Read
	 * construction, the Facets copy, the field-by-field diff and the recorded-map lookup.
	 */
	private fun warmUp(
		routeTable: RouteTable,
		recorded: Map<Long, Recorded>
	) {
		val empty = DispatchLoopSnapshot.EMPTY
		val read =
			Read(
				0L,
				empty.snapshot,
				empty.queuedTrains,
				Facets.of(empty),
				RouteTableNavigatorOracle.readAll(routeTable) == routeTable
			)
		readProblems(read, Recorded(empty.snapshot, empty.queuedTrains, Facets.of(empty)))
		// Warms the recorded-map lookup the pairing scan performs.
		recorded[0L]
	}

	private fun assertCoverage(
		reader: ReaderProbe,
		recorder: Recorder,
		comparator: PlanningSnapshotLiveComparator
	) {
		val withTrains = reader.reads.filter { it.tick > 0L && it.copy.trainPositions.isNotEmpty() }
		assertThat(withTrains.map { it.tick }.toSet().size, name = "distinct ticks read off-thread with trains")
			.isGreaterThanOrEqualTo(MIN_TICKS_READ_WITH_TRAINS)
		assertThat(reader.comparedDuringRun, name = "reads compared during the run").isGreaterThan(0)
		assertThat(reader.reads.count { it.copy.routes.isNotEmpty() }, name = "reads with routes").isGreaterThan(0)
		assertThat(reader.reads.count { it.copy.signalClearances.isNotEmpty() }, name = "reads with clearances")
			.isGreaterThan(0)
		assertThat(
			reader.reads.count {
				it.copy.switches.any { s ->
					s.ownerTrainId != null
				}
			},
			name = "reads with owned switches"
		).isGreaterThan(0)
		assertThat(reader.reads.count { it.copy.queuedTrains.isNotEmpty() }, name = "reads with queued trains")
			.isGreaterThan(0)
		assertThat(comparator.comparedSwitchReadings, name = "compared switch readings").isGreaterThan(0)
		assertThat(comparator.comparedRouteReadings, name = "compared route readings").isGreaterThan(0)
		assertThat(recorder.comparedSectionReadings, name = "compared section readings").isGreaterThan(0)
		assertThat(recorder.comparedQueueReadings, name = "compared queue readings").isGreaterThan(0)
		assertThat(recorder.entriesSeen.size, name = "distinct queued entry InOuts").isGreaterThanOrEqualTo(2)
		assertThat(recorder.multiQueueTicks, name = "ticks with two or more queued trains").isGreaterThan(0)
		// The Praha control arm never refuses a reservation (ContentionReadingLiveEqualityTest), so the
		// contention facet is compared empty at every tick here; the comparator still compares it.
		assertThat(comparator.comparedTicks, name = "ticks compared with live state").isGreaterThan(0)
	}

	/**
	 * The simulation-thread side: compares the section names and the queue of each published snapshot
	 * with live state, records the reference of the tick, and takes the navigator answer once.
	 */
	private class Recorder(
		private val ctx: DefaultSimulationContext,
		private val loop: ShuntingLoop,
		private val reader: ReaderProbe,
		private val recorded: MutableMap<Long, Recorded>
	) {
		private val liveBlocks =
			ctx
				.getGraph()
				.values()
				.filterIsInstance<DynamicTrackBlock>()
				.distinct()
		private val inOutNames = ctx.getInOuts().map { it.name }.toSet()
		private val queueOracle = mutableListOf<Pair<String, String>>()
		private val collected = mutableListOf<String>()

		val mismatches: List<String> get() = collected
		var navigatorAnswer: Map<String, Map<RoutePair, List<List<String>>>>? = null
			private set
		var comparedSectionReadings = 0
			private set
		var comparedQueueReadings = 0
			private set
		var multiQueueTicks = 0
			private set
		val entriesSeen = mutableSetOf<String>()

		init {
			ctx.onTrainJourneyEvent { event ->
				when (event) {
					is TrainJourneyEvent.Queued -> queueOracle += event.trainId to event.entryInOut
					is TrainJourneyEvent.Admitted -> queueOracle.removeAll { it.first == event.trainId }
					is TrainJourneyEvent.Exited, is TrainJourneyEvent.StoodOnStationTrack -> Unit
				}
			}
		}

		fun wrap(delegate: ControlStepListener): ControlStepListener =
			ControlStepListener {
				val published = loop.latestDispatchLoopSnapshot()
				compareSections(published)
				compareQueue(published)
				recorded[published.tick] = Recorded(published.snapshot, published.queuedTrains, Facets.of(published))
				if (navigatorAnswer == null && published.snapshot.routes.isNotEmpty()) {
					navigatorAnswer = RouteTableNavigatorOracle.navigatorAnswer(ctx)
				}
				if (published.tick % HANDSHAKE_EVERY == 0L) reader.awaitTick(published.tick)
				delegate.onControlStep()
			}

		private fun compareSections(published: DispatchLoopSnapshot) {
			val tick = published.tick
			val byId = published.snapshot.blocks.associateBy { it.sectionId }
			if (byId.size != liveBlocks.size) {
				collected += "tick $tick: ${byId.size} section readings for ${liveBlocks.size} blocks"
			}
			for (block in liveBlocks) {
				val sectionId = liveSectionId(block)
				val reading = byId[sectionId]
				val stableId = BlockIdentity.stableBlockId(block)
				when {
					reading == null -> collected += "tick $tick: no reading for section $sectionId"
					reading.blockId != stableId -> collected += "tick $tick: $sectionId blockId ${reading.blockId} != live $stableId"
					reading.state != block.getState() ->
						collected += "tick $tick: $sectionId state ${reading.state} != live ${block.getState()}"
				}
				comparedSectionReadings++
			}
		}

		private fun compareQueue(published: DispatchLoopSnapshot) {
			val readings = published.queuedTrains.map { it.trainId to it.entryInOutName }
			if (readings != queueOracle) collected += "tick ${published.tick}: queue $readings != live $queueOracle"
			for ((train, entry) in readings) {
				if (entry !in inOutNames) collected += "tick ${published.tick}: $train entry '$entry' is no InOut"
				entriesSeen += entry
			}
			comparedQueueReadings += readings.size
			if (readings.size >= 2) multiQueueTicks++
		}

		private fun liveSectionId(block: DynamicTrackBlock): String {
			val grid = ctx.getRailWayNetGrid()
			return block
				.ends()
				.map { end -> checkNotNull(grid.getLocation(end as Cell)) { "end $end of a graph block has no grid location" } }
				.sortedWith(Array2DMap.POINT_COMPARATOR)
				.joinToString("-") { "(${it.x},${it.y})" }
		}
	}

	private fun orphan(read: Read): List<String> =
		if (read.tick == 0L) {
			listOfNotNull(read.copy.takeIf { it != Facets.of(DispatchLoopSnapshot.EMPTY) }?.let { "tick 0 read carries $it" })
		} else {
			listOf("tick ${read.tick} read, but the simulation thread recorded no such tick")
		}

	private fun changedAfterPublication(recorded: Map<Long, Recorded>): List<Long> =
		recorded
			.filterValues {
				Facets.of(DispatchLoopSnapshot(it.queuedTrains, emptyList(), emptyList(), 0L, it.snapshot)) !=
					it.copy
			}.keys
			.sorted()

	private companion object {
		const val END_TIME: Long = 600L
		const val SEED: Long = 1583L
		const val TRAINS = 6
		const val MAX_CONCURRENT = 4
		const val HANDSHAKE_EVERY = 5L
		const val HANDSHAKE_TIMEOUT_SECONDS = 10L
		const val HANDSHAKE_POLL_NANOS = 100_000L
		const val READER_JOIN_TIMEOUT_SECONDS = 30L
		const val MIN_TICKS_READ_WITH_TRAINS = 10

		/** Every facet of [read] compared with [reference], field by field; the problems found. */
		fun readProblems(
			read: Read,
			reference: Recorded
		): List<String> {
			val tick = read.tick
			val problems = mutableListOf<String>()
			if (read.snapshot !== reference.snapshot) problems += "tick $tick: read a snapshot that is not the published one"
			if (read.queuedTrains !== reference.queuedTrains) {
				problems += "tick $tick: read a queue that is not the published one"
			}
			val actual = read.copy
			val expected = reference.copy
			problems += diff(tick, "switch", actual.switches, expected.switches)
			problems += diff(tick, "route", actual.routes, expected.routes)
			problems += diff(tick, "signal clearance", actual.signalClearances, expected.signalClearances)
			problems += diff(tick, "contention", actual.contentions, expected.contentions)
			problems += diff(tick, "train", actual.trainPositions, expected.trainPositions)
			problems += diff(tick, "section", actual.sections, expected.sections)
			problems += diff(tick, "queued train", actual.queuedTrains, expected.queuedTrains)
			return problems
		}

		private fun <T> diff(
			tick: Long,
			facet: String,
			actual: List<T>,
			expected: List<T>
		): List<String> =
			buildList {
				if (actual.size != expected.size) add("tick $tick: ${actual.size} $facet readings, reference has ${expected.size}")
				actual.zip(expected).forEachIndexed { index, (read, reference) ->
					if (read != reference) add("tick $tick $facet #$index: read $read != reference $reference")
				}
			}
	}
}

/** One run of [PlanningSnapshotOffThreadPrahaProof] in the CI gate. */
@Tag("integration-test")
class PlanningSnapshotOffThreadPrahaTest : PlanningSnapshotOffThreadPrahaProof() {
	@Test
	fun offThreadReadsOfThePrahaPlanningSnapshotEqualTheSimulationThreadReferenceOfTheirTick() =
		proveOffThreadReadsEqualTheReferenceOfTheirTick()
}

/** The 50 repetitions of [PlanningSnapshotOffThreadPrahaProof]: more thread interleavings of the same proof. */
@Tag("heavy-test")
class PlanningSnapshotOffThreadPrahaHeavyTest : PlanningSnapshotOffThreadPrahaProof() {
	@RepeatedTest(50)
	fun offThreadReadsOfThePrahaPlanningSnapshotEqualTheSimulationThreadReferenceOfTheirTick() =
		proveOffThreadReadsEqualTheReferenceOfTheirTick()
}
