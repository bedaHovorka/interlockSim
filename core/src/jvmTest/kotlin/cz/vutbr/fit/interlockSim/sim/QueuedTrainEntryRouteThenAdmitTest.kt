/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Issue #1415: a queued train's entry route set before approval, then admitted; it enters on the preset route.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.RouteTableBuilder
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.withLogOf
import cz.vutbr.fit.interlockSim.util.sectionIdsOf
import io.github.oshai.kotlinlogging.KotlinLogging
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.component.get

/**
 * Issue #1415 (TSE ruling R5 case 2; P21 final ruling, "the InOutWorker check"): the one new kernel
 * path the entry InOut opens. A queued train `T` is given its entry route through
 * [DefaultNetworkActuatorPort.requestRoute] before the rule-based step approves it; then it must enter
 * on that route and run normally.
 *
 * Observed mechanism (Červený Újezd, 2026-12-02): the train's `InOutWorker` never issues its own
 * request. Its `pathFree` condition reads the route the train already holds as not free, so the worker
 * waits; the admitted train sees its reserved route and its cleared signal and enters on it, leaving the
 * queue, and the worker resumes with "queue became empty while waiting". So the pass condition is the
 * railway outcome (the train enters within 60 s, leaves by its timetable exit, nothing is refused or
 * fails), not a worker `APPROVAL` line; the log line the worker writes, if any, is reported.
 *
 * - **Červený Újezd** (single-route pairs, `maxPerPair = 1`): at the first tick a queued train appears,
 *   its first offered entry route ([RouteTable.firstOfferedEntryRoute]) is reserved for it. It must be
 *   `Reserved`; `T` is admitted, its front is on the network within 60 simulated seconds of admission,
 *   `T` leaves by its timetable exit, there is no `APPROVAL_ERROR` and no non-contiguous wait for `T`, and
 *   the run's entered and exited totals equal the same seed's run without the preset route.
 * - **Praha** (the stop-and-report check): on the first InOut `E` in name order whose one elementary
 *   pair has two or more routes, the non-first variant is set: `routes[0]` is made unavailable by a
 *   dummy blocker holding one of its sections that `routes[1]` does not use, the route is requested,
 *   and the blocker released. The request must reserve exactly `routes[1]`'s sections, and the same
 *   pass conditions as above apply. A failure here is a finding to report (it blocks #1480), not a
 *   kernel patch in #1415; the test is never disabled.
 *
 * The loops are built by hand (as in `PrahaEntryPlatformExitTest`): the test hook must run inside the
 * control step, before the rule-based dispatcher's own listener.
 */
@Tag("integration-test")
class QueuedTrainEntryRouteThenAdmitTest : KoinTestBase() {
	private companion object {
		private val logger = KotlinLogging.logger {}

		const val END_TIME: Long = 600L
		const val SEED: Long = 0L
		const val PRAHA_TRAINS: Int = 8
		const val PRAHA_MAX_CONCURRENT: Int = 4
		const val ENTRY_DEADLINE_SECONDS: Double = 60.0
		const val BLOCKER: String = "blocker-1415"
		const val SIM_LOGGER: String = "cz.vutbr.fit.interlockSim.sim.InOutWorker"

		/** How many of the entry worker's log lines the run summary quotes. */
		const val WORKER_LINES: Int = 6
	}

	/** What the preset did at its tick. */
	private class Preset(
		val trainId: String,
		val entry: String,
		val route: RouteTableEntry,
		val result: RouteRequestResult,
		val reservedSectionIds: Set<String>,
		val tick: Long
	)

	/** One run: the totals, the preset (if any), the journey events and the sim log lines. */
	private class Outcome(
		val entered: Int,
		val exited: Int,
		val preset: Preset?,
		val journey: List<TrainJourneyEvent>,
		val log: List<ILoggingEvent>,
		val presetEnteredAt: Double?
	)

	private fun context(xml: String): DefaultSimulationContext =
		CommonTestFixtures.parseSimulationContext(xml, get()).tracked().also { it.getInOuts() }

	/**
	 * Runs [loop] on [ctx] with the synchronous rule-based wiring. When [choose] is given, the first
	 * tick on which it picks a queued train runs [presetFor] for that train before the dispatcher step.
	 */
	private fun run(
		ctx: DefaultSimulationContext,
		loop: ShuntingLoop,
		choose: ((List<QueuedTrainObservation>) -> QueuedTrainObservation?)?,
		presetFor: (QueuedTrainObservation, Long) -> Preset
	): Outcome {
		wireSynchronousDispatcher(ctx, loop)
		val dispatcherStep = checkNotNull(loop.controlStepListener)
		var preset: Preset? = null
		var presetEnteredAt: Double? = null
		if (choose != null) {
			loop.controlStepListener =
				ControlStepListener {
					val published = loop.latestDispatchLoopSnapshot()
					val chosen = preset
					if (chosen == null) {
						choose(published.queuedTrains)?.let { preset = presetFor(it, published.tick) }
					} else if (presetEnteredAt == null) {
						val front =
							published.snapshot.trainPositions
								.firstOrNull { it.trainId == chosen.trainId }
								?.frontSectionName
						if (front != null) presetEnteredAt = published.snapshot.simTime
					}
					dispatcherStep.onControlStep()
				}
		}
		ctx.setMainProcess(loop)
		val journey = mutableListOf<TrainJourneyEvent>()
		ctx.onTrainJourneyEvent { journey += it }
		var log: List<ILoggingEvent> = emptyList()
		withLogOf(SIM_LOGGER, Level.DEBUG) { appender ->
			ctx.run()
			log = appender.list.toList()
		}
		return Outcome(loop.getTrainsEntered(), loop.getTrainsExited(), preset, journey, log, presetEnteredAt)
	}

	/** Requests [route] for [train] through the actuator port and records what it reserved. */
	private fun requestEntryRoute(
		ctx: DefaultSimulationContext,
		train: QueuedTrainObservation,
		route: RouteTableEntry,
		tick: Long
	): Preset {
		val result = DefaultNetworkActuatorPort(env = ctx).requestRoute(train.trainId, route.fromName, route.toName)
		val registry = ctx.scope.get<PathReservationRegistry>()
		val sectionIds = sectionIdsOf(ctx)
		val reserved = registry.getBlocks(train.trainId).map { sectionIds.getValue(it) }.toSet()
		return Preset(train.trainId, train.entryInOutName, route, result, reserved, tick)
	}

	/** The pass conditions for the preset train, shared by both stations. */
	private fun assertPresetTrainEnteredAndExited(
		label: String,
		outcome: Outcome
	) {
		val preset = checkNotNull(outcome.preset) { "$label: no queued train was preset" }
		val train = preset.trainId
		val workerLines =
			outcome.log.filter {
				"InOutWorker ${preset.entry}" in it.formattedMessage ||
					"train $train" in it.formattedMessage
			}
		logger.info {
			"$label #1415: preset $train at ${preset.entry} tick ${preset.tick} -> ${preset.route.toName} " +
				"result=${preset.result} reserved=${preset.reservedSectionIds} enteredAt=${outcome.presetEnteredAt} " +
				"worker=${workerLines.take(WORKER_LINES).map { it.formattedMessage }}"
		}
		assertThat(preset.result, name = "$label: preset result").isInstanceOf(RouteRequestResult.Reserved::class)

		val errors =
			outcome.log.filter {
				"APPROVAL_ERROR" in it.formattedMessage ||
					"path setup failed" in it.formattedMessage
			}
		assertThat(errors.map { it.formattedMessage }, name = "$label: APPROVAL_ERROR lines").isEmpty()
		val nonContiguous =
			outcome.log.filter {
				it.formattedMessage.contains("for train $train ") && "APPROVAL_DENIED" in it.formattedMessage
			}
		assertThat(nonContiguous.map { it.formattedMessage }, name = "$label: refused entries of $train").isEmpty()

		val admitted =
			outcome.journey.filterIsInstance<TrainJourneyEvent.Admitted>().firstOrNull { it.trainId == train }
		assertThat(admitted, name = "$label: $train admitted").isNotNull()
		// The ruled mechanism (TSE, #1415 round 1): the worker's pathFree reads the train's own route as
		// not free, so the worker never reserves for it. If that changes, this fails and the mechanism is
		// ruled again.
		val workerGrant = outcome.log.filter { "Path reserved successfully for train $train," in it.formattedMessage }
		assertThat(workerGrant.map { it.formattedMessage }, name = "$label: worker reservations for $train").isEmpty()

		val enteredAt = outcome.presetEnteredAt
		assertThat(enteredAt, name = "$label: $train front on the network").isNotNull()
		assertThat(enteredAt!! - admitted!!.time <= ENTRY_DEADLINE_SECONDS, name = "$label: $train entered within 60 s")
			.isTrue()

		val queued = outcome.journey.filterIsInstance<TrainJourneyEvent.Queued>().first { it.trainId == train }
		val exited = outcome.journey.filterIsInstance<TrainJourneyEvent.Exited>().firstOrNull { it.trainId == train }
		assertThat(exited?.actualExitInOut, name = "$label: $train exit").isEqualTo(queued.plannedExit)
	}

	@Test
	fun `cervenyUjezd - a queued train given its first offered entry route enters and exits normally`() {
		val baselineCtx = context(NetworkResources.CERVENY_UJEZD_XML)
		val baseline = run(baselineCtx, cuLoop(baselineCtx), null) { _, _ -> error("no preset in the baseline") }

		val ctx = context(NetworkResources.CERVENY_UJEZD_XML)
		val table = RouteTableBuilder.build(ctx)
		val outcome =
			run(ctx, cuLoop(ctx), { queued -> queued.firstOrNull() }) { train, tick ->
				val route = checkNotNull(table.firstOfferedEntryRoute(train.entryInOutName)) { "no entry route" }
				requestEntryRoute(ctx, train, route, tick)
			}

		assertPresetTrainEnteredAndExited("cervenyUjezd", outcome)
		assertThat(outcome.preset!!.reservedSectionIds, name = "reserved sections")
			.isEqualTo(
				outcome.preset.route.sectionIds
					.toSet()
			)
		assertThat(outcome.entered, name = "entered, preset vs baseline").isEqualTo(baseline.entered)
		assertThat(outcome.exited, name = "exited, preset vs baseline").isEqualTo(baseline.exited)
	}

	/** The Červený Újezd control arm: 600 s, seed [SEED], the topology capacity. */
	private fun cuLoop(ctx: DefaultSimulationContext): ShuntingLoop = ShuntingLoop(ctx, END_TIME, seed = SEED)

	@Test
	fun `praha - a queued train given a non-first entry route variant enters and exits normally`() {
		val ctx = context(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML)
		val table = RouteTableBuilder.build(ctx)
		val multiRoute =
			ctx
				.getInOuts()
				.map { it.name }
				.filter { it.isNotBlank() }
				.sorted()
				.firstNotNullOfOrNull { entry -> multiRouteEntry(table, entry) }
		// Pins the CURRENT fact: no Praha entry has a multi-route first pair. The variant check below arms
		// (runs, and the pin then fails, prompting an update) when the fixture gains a multi-route entry.
		multiRoute?.let { (entry, routes) -> checkNonFirstVariantEntersAndExits(ctx, entry, routes) }
		assertThat(multiRoute, name = "Praha multi-route entry").isNull()
	}

	private fun checkNonFirstVariantEntersAndExits(
		ctx: DefaultSimulationContext,
		entry: String,
		routes: List<RouteTableEntry>
	) {
		val blockedSection = routes[0].sectionIds.first { it !in routes[1].sectionIds }
		logger.info {
			"Praha #1415 check: E=$entry next=${routes[0].toName} routes[0]=${routes[0].sectionIds} " +
				"routes[1]=${routes[1].sectionIds} blocked=$blockedSection seed=$SEED"
		}

		val loop =
			ShuntingLoop(
				ctx,
				END_TIME,
				maxConcurrentTrains = PRAHA_MAX_CONCURRENT,
				seed = SEED,
				maxTrains = PRAHA_TRAINS,
				switchLegalPairsOnly = true
			)
		val outcome =
			run(ctx, loop, { queued -> queued.firstOrNull { it.entryInOutName == entry } }) { train, tick ->
				val registry = ctx.scope.get<PathReservationRegistry>()
				val block = sectionIdsOf(ctx).entries.single { it.value == blockedSection }.key
				val blocking = registry.registerAtomic(BLOCKER, listOf(block))
				check(blocking is PathReservationRegistry.RegistrationResult.Success) {
					"blocker could not hold $blockedSection: $blocking"
				}
				try {
					requestEntryRoute(ctx, train, routes[0], tick)
				} finally {
					registry.unregister(BLOCKER)
				}
			}

		assertPresetTrainEnteredAndExited("praha", outcome)
		assertThat(outcome.preset!!.reservedSectionIds, name = "reserved sections are the routes[1] variant")
			.isEqualTo(routes[1].sectionIds.toSet())
	}

	/** [entry] and its pair's routes when that pair has two or more routes, else `null`. */
	private fun multiRouteEntry(
		table: RouteTable,
		entry: String
	): Pair<String, List<RouteTableEntry>>? {
		val next = table.pairs.singleOrNull { it.fromName == entry } ?: return null
		val routes = (table.lookup(entry, next.toName) as? RouteLookup.Found)?.routes ?: return null
		return if (routes.size >= 2) entry to routes else null
	}
}
