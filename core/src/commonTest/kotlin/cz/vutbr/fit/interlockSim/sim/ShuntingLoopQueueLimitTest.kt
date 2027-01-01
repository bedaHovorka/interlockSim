/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isLessThan
import assertk.assertions.isNotEmpty
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.command.replay.RailwayEvent
import cz.vutbr.fit.interlockSim.command.replay.RailwayEventLog
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.koin.core.component.get
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Issue #1977: a run with no end time keeps at most [ShuntingLoop.ENDLESS_RUN_QUEUE_LIMIT] trains waiting at each
 * entry; the random generator waits while one entry is full.
 */
class ShuntingLoopQueueLimitTest : CommonKoinTestBase() {
	private companion object {
		const val LONG_ENTRY_METRES = 1500.0
		const val LONG_RUN_SECONDS = 1800.0
		const val SHORT_RUN_END: Long = 600L
		const val STANDSTILL_SECONDS = 180
	}

	private fun longEntryContext(): DefaultSimulationContext =
		CommonTestFixtures
			.parseSimulationContext(NetworkResources.vyhybnaWithEntryBlocks(LONG_ENTRY_METRES), get())
			.tracked()
			.also { it.getInOuts() }

	private fun vyhybnaContext(): DefaultSimulationContext = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()

	/** Wires the rule-based dispatcher and runs [probe] at each control step, before the dispatcher decides. */
	private fun dispatched(
		context: DefaultSimulationContext,
		loop: ShuntingLoop,
		probe: () -> Unit
	) {
		loop.installStallDeferral()
		wireSynchronousDispatcher(context, loop)
		val dispatcher = requireNotNull(loop.controlStepListener)
		loop.controlStepListener =
			ControlStepListener {
				probe()
				dispatcher.onControlStep()
			}
		context.setMainProcess(loop)
	}

	private fun longestQueue(loop: ShuntingLoop): Int =
		loop
			.getLatestObservation()
			.queuedTrains
			.groupingBy { it.entryInOutName }
			.eachCount()
			.values
			.maxOrNull() ?: 0

	/** What a run on the long entry blocks saw. */
	private data class QueueRun(
		val longest: Int,
		val enteredWhenFirstFull: Int?,
		val entered: Int
	)

	private fun runQueueRun(
		context: DefaultSimulationContext,
		loop: ShuntingLoop
	): QueueRun {
		var longest = 0
		var enteredWhenFirstFull: Int? = null
		dispatched(context, loop) {
			val queue = longestQueue(loop)
			longest = maxOf(longest, queue)
			if (queue >= ShuntingLoop.ENDLESS_RUN_QUEUE_LIMIT && enteredWhenFirstFull == null) {
				enteredWhenFirstFull = loop.getTrainsEntered()
			}
			if (Process.time() >= LONG_RUN_SECONDS) context.stop()
		}
		context.run()
		return QueueRun(longest, enteredWhenFirstFull, loop.getTrainsEntered())
	}

	@Test
	fun `a run with no end time keeps at most three trains at each entry and generation resumes`() {
		val context = longEntryContext()
		val run = runQueueRun(context, ShuntingLoop(context, ShuntingLoop.NO_END_TIME))

		assertThat(run.longest, name = "longest queue at one entry").isEqualTo(ShuntingLoop.ENDLESS_RUN_QUEUE_LIMIT)
		assertThat(run.entered, name = "trains entered at the end of the run")
			.isGreaterThan(requireNotNull(run.enteredWhenFirstFull) + ShuntingLoop.ENDLESS_RUN_QUEUE_LIMIT)
	}

	@Test
	fun `a run with an end time has no limit`() {
		val context = longEntryContext()
		val loop = ShuntingLoop(context, LONG_RUN_SECONDS.toLong() * 2)
		var longest = 0
		dispatched(context, loop) {
			longest = maxOf(longest, longestQueue(loop))
			// One train more than the limit shows it; the rest of the run adds nothing.
			if (longest > ShuntingLoop.ENDLESS_RUN_QUEUE_LIMIT || Process.time() >= LONG_RUN_SECONDS) context.stop()
		}

		context.run()

		assertThat(loop.maxQueuedTrainsPerEntry, name = "limit of a run with an end time").isNull()
		assertThat(longest, name = "longest queue without a limit").isGreaterThan(ShuntingLoop.ENDLESS_RUN_QUEUE_LIMIT)
	}

	@Test
	fun `the queue limit must be positive`() {
		val context = vyhybnaContext()

		assertFailsWith<IllegalArgumentException> {
			ShuntingLoop(context, SHORT_RUN_END, maxQueuedTrainsPerEntry = 0)
		}
	}

	private fun eventsOfVyhybna(limit: Int?): List<RailwayEvent> {
		val context = vyhybnaContext()
		val loop = ShuntingLoop(context, SHORT_RUN_END, maxQueuedTrainsPerEntry = limit)
		val log = RailwayEventLog(context).also { it.attach() }
		var longest = 0
		dispatched(context, loop) { longest = maxOf(longest, longestQueue(loop)) }
		context.run()
		assertThat(longest, name = "longest queue on vyhybna").isLessThan(ShuntingLoop.ENDLESS_RUN_QUEUE_LIMIT)
		return log.freeze().events
	}

	@Test
	fun `a limit that is never reached changes no event`() {
		val unlimited = eventsOfVyhybna(limit = null)

		assertThat(unlimited, name = "events").isNotEmpty()
		assertThat(eventsOfVyhybna(ShuntingLoop.ENDLESS_RUN_QUEUE_LIMIT), name = "events with the limit")
			.isEqualTo(unlimited)
	}

	@Test
	fun `one full entry pauses all entries and the run reaches its end time while the generator waits`() {
		val context = vyhybnaContext()
		val loop = ShuntingLoop(context, SHORT_RUN_END, maxQueuedTrainsPerEntry = 1)
		context.setMainProcess(loop)

		context.run()

		assertThat(loop.getTrainsEntered(), name = "trains queued at all entries together").isEqualTo(1)
		assertThat(
			context
				.getMetricsServices()
				.getMetricsCollectionService()
				.runEndSummary()
				.classification,
			name = "run end"
		).isEqualTo(RunEndClassification.NATURAL_COMPLETION)
	}

	@Test
	fun `a standstill still ends the run while the generator waits`() {
		val context = vyhybnaContext()
		val loop = ShuntingLoop(context, SHORT_RUN_END, maxQueuedTrainsPerEntry = 1)
		loop.installStallDeferral()
		var admitted: String? = null
		var queuedLast = 0
		loop.controlStepListener =
			ControlStepListener {
				val queued = loop.getLatestObservation().queuedTrains
				queuedLast = queued.size
				// One train is admitted and nobody sets its route past the home signal.
				if (admitted == null && queued.isNotEmpty()) {
					val train = queued.first()
					loop.approveQueuedTrain(train.trainId)
					val entry = context.getInOuts().single { it.name == train.entryInOutName }
					val reservations = context.getRoutingServices().getPathReservationService()
					reservations.reservePathToAnyNextSemaphore(train.trainId, entry)
					admitted = train.trainId
				}
			}
		context.setMainProcess(loop)

		context.run()

		assertThat(
			context
				.getMetricsServices()
				.getMetricsCollectionService()
				.runEndSummary()
				.classification,
			name = "run end"
		).isEqualTo(RunEndClassification.TERMINATED_EARLY)
		// The stop is the standstill of the admitted train before a free route that nobody sets, not another error.
		val failure = checkNotNull(context.runEnd.value?.failure)
		val stop = checkNotNull(failure.cause) as SimulationException
		val standstill = checkNotNull(stop.getObject()) as StandstillDetails
		assertThat(standstill.train, name = "standing train").isEqualTo(admitted)
		assertThat(standstill.atEntry, name = "stands at its entry InOut").isFalse()
		assertThat(standstill.routeFree, name = "a route is free").isTrue()
		assertThat(standstill.waitedSeconds, name = "seconds waited").isEqualTo(STANDSTILL_SECONDS)
		assertThat(queuedLast, name = "queued trains at the standstill: the generator was paused").isEqualTo(1)
		assertThat(requireNotNull(context.lastRunEndTime), name = "run end time").isLessThan(SHORT_RUN_END.toDouble())
	}

	@Test
	fun `terminate during a pause stops the drawing of trains`() {
		val context = vyhybnaContext()
		val loop = ShuntingLoop(context, SHORT_RUN_END, maxQueuedTrainsPerEntry = 1)
		var terminatedAt: Double? = null
		var pausedBefore = false
		var callerWentOn = false
		var freed = false
		loop.controlStepListener =
			ControlStepListener {
				val queued = loop.getLatestObservation().queuedTrains
				val stopped = terminatedAt
				if (stopped == null) {
					// Late enough for the generator to have found the queue full and to be in its pause.
					if (queued.isNotEmpty() && Process.time() >= 300.0) {
						terminatedAt = Process.time()
						pausedBefore = loop.isTrainGeneratorPaused
						loop.trainGenerator.terminate()
						callerWentOn = true
					}
				} else if (!freed) {
					// The queue is empty again: a generator that still runs would queue a train within a second.
					loop.approveQueuedTrain(queued.first().trainId)
					freed = true
				} else if (Process.time() >= stopped + 100.0) {
					context.stop()
				}
			}
		context.setMainProcess(loop)

		context.run()

		assertThat(pausedBefore, name = "the generator was paused at terminate").isTrue()
		assertThat(callerWentOn, name = "the caller of terminate went on").isTrue()
		assertThat(loop.getTrainsEntered(), name = "trains queued after terminate").isEqualTo(1)
	}

	@Test
	fun `planned arrivals are never held back`() {
		val context = vyhybnaContext()
		val length = Generator.TRAIN_LENGTH_METRES
		val plan = (1..5).map { PlannedEntry(it, "A", "B", it.toDouble(), it.toDouble(), length) }
		val arrivals = PlannedArrivals { plan }
		val loop = ShuntingLoop(context, SHORT_RUN_END, plannedArrivals = arrivals, maxQueuedTrainsPerEntry = 1)
		context.setMainProcess(loop)

		context.run()

		assertThat(loop.getTrainsEntered(), name = "planned trains queued").isEqualTo(plan.size)
	}
}
