/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.3 (Issue #1591): the measurement of the Praha peak control arm.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.PrahaPeakControlRunProbe.WaitState
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.agents.StationCapacity
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RuleBasedPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.sim.Dispatcher
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.TrainJourneyEvent
import cz.vutbr.fit.interlockSim.sim.onTrainJourneyEvent
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.timetable.LateAndBunched
import cz.vutbr.fit.interlockSim.timetable.PlannedEntries
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import org.koin.test.get
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/**
 * The measurement of the Praha peak control arm (Issue #1591), run by hand (`heavy-test`, never in CI): the rule-based
 * arm on the 24 trains of the #1489 timetable at the 5400 s horizon, for the no-disturbance setting and the seeds
 * [SEEDS] of the normal range. Per run it reads the run JSON and the [PrahaPeakControlRunProbe]:
 *
 * - the seed rule (natural completion of the seed's traffic, class A blind 0);
 * - every wait of 60 s or more (train, place, start, length, held / dwelling / neither), the longest wait of a ready
 *   train at a home signal and at a departure signal, the 60 s stall WARNs and the 180 s error stops of
 *   `Train.waitForPathOrReportStall`;
 * - the decisions per control tick and per simulated minute (p50, p95);
 * - the idle clock of the idle-work trigger replayed over the run (its known limit: a correct long wait at a signal
 *   counts as actionable work);
 * - the expiry counts, the longest own-exit wait against 96 s, the station-track deviations;
 * - the exit-bar figures (half of the fewest own-InOut exits over the naturally completed runs, rounded up).
 *
 * Issue #1643 measures the 16-train level ([PrahaPeakTimetable.Level.LEVEL_16], example `prahaHlavniNadraziLevel16`)
 * the same way, in its own test method; its report goes to `build/reports/peak-control-arm/level16-measurements.md`.
 * Issue #1642 measures the late-and-bunched arm on the level (`prahaHlavniNadraziLevel16LateBunched`) the same way,
 * in its own test method; its report goes to `build/reports/peak-control-arm/level16-late-bunched-measurements.md`.
 *
 * The report goes to the console and to `build/reports/peak-control-arm/measurements.md`. The only assertion is
 * that each run produced a run JSON and a probe record: the figures are findings for the traffic-simulation-expert
 * ruling on #1591, not a gate.
 */
@Tag("heavy-test")
@DisplayName("Praha peak and level-16 control arms (#1591, #1643): waits, decisions and exit-bar figures")
class PrahaPeakControlArmMeasurementTest : KoinTestBase() {
	private var currentProbe: PrahaPeakControlRunProbe? = null

	override fun getTestModule(): Module =
		module {
			// The probing planner is a module of its own, included after testModuleFull: Koin loads a module before
			// the modules it includes, so a definition next to the includes would be overridden by them.
			includes(
				testModuleFull,
				module {
					factory<DispatcherPlanner> { (capacity: StationCapacity) ->
						PrahaPeakControlRunProbe.ProbingPlanner(
							RuleBasedPlanAdapter(get<Dispatcher> { parametersOf(capacity) })
						) { currentProbe }
					}
				}
			)
		}

	/**
	 * A measured traffic level: its example, its trains, its horizon and its traffic for a seed (`null`: no
	 * disturbance, measured only where [withNoDisturbance] holds).
	 */
	private data class MeasuredLevel(
		val title: String,
		val example: String,
		val trains: Int,
		val longestPlannedDwellSeconds: Double,
		val reportFile: String,
		val horizon: String = PEAK_HORIZON,
		val withNoDisturbance: Boolean = true,
		val traffic: (Long?) -> ExampleRegistry.LoopTraffic
	)

	/** One measured run. */
	private data class Measured(
		val label: String,
		val snapshot: DispatcherRunSnapshot,
		val classABlind: Int,
		val classAFallback: Int,
		val classB: Int,
		val probe: PrahaPeakControlRunProbe,
		val wallSeconds: Double,
		val journeys: List<TrainJourneyEvent>,
		val entryNumbers: Map<String, Int>
	)

	private fun measure(
		root: Path,
		seed: Long?,
		level: MeasuredLevel
	): Measured {
		val label = if (seed == null) "no disturbance" else "seed $seed"
		// One runs root for every run of the test: the DispatcherRunConfig singleton reads it once per Koin start.
		val runsRoot = Files.createDirectories(root.resolve("runs"))
		val seen = DefaultRunSnapshotStore(runsRoot).readAll(runsRoot).map { it.runId }.toSet()
		val example = level.example
		val horizon = level.horizon
		val probe = PrahaPeakControlRunProbe()
		val capture = PrahaPeakControlRunProbe.StallLogCapture(probe)
		currentProbe = probe
		val previous = System.getProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
		System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, runsRoot.toString())
		val started = System.nanoTime()
		val journeys = java.util.concurrent.CopyOnWriteArrayList<TrainJourneyEvent>()
		val loop: ShuntingLoop
		try {
			capture.install()
			val context =
				get<ExampleRegistry>().ruleBasedAgentShuntingLoopExample(
					get(),
					arrayOf("example", example, horizon),
					BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
					level.traffic(seed)
				) as DefaultSimulationContext
			loop = context.mainProcess as ShuntingLoop
			probe.attach(loop)
			context.onTrainJourneyEvent { journeys += it }
			get<Main>().runExampleContext(context, horizon.toDouble(), example)
		} finally {
			capture.uninstall()
			currentProbe = null
			if (previous == null) {
				System.clearProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
			} else {
				System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, previous)
			}
		}
		val wall = (System.nanoTime() - started) / NANOS_PER_SECOND
		val snapshot = DefaultRunSnapshotStore(runsRoot).readAll(runsRoot).single { it.runId !in seen }
		return Measured(
			label,
			snapshot,
			loop.getWrongOutClassA() - loop.getWrongOutClassAFallback(),
			loop.getWrongOutClassAFallback(),
			loop.getWrongOutClassB(),
			probe,
			wall,
			journeys.toList(),
			loop.getPlannedEntryLog().associate { it.trainName to it.number }
		)
	}

	@Test
	@Timeout(value = 3600, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `measure the peak control arm`(
		@TempDir root: Path
	) = measureLevel(root, PEAK)

	/** Issue #1643: the same measurement on the 16-train level. */
	@Test
	@Timeout(value = 3600, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `measure the level-16 control arm`(
		@TempDir root: Path
	) = measureLevel(root, LEVEL_16)

	/**
	 * Issue #1642: the late-and-bunched control arm at 7200 s on the seeds, side by side with the normal range of the
	 * level on the same seeds at the same horizon, and the delay figures per train against the no-disturbance run.
	 */
	@Test
	@Timeout(value = 3600, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `measure the level-16 late-and-bunched control arm`(
		@TempDir root: Path
	) {
		val late = SEEDS.map { measure(root, it, LEVEL_16_LATE_BUNCHED) }
		val reference = measure(root, null, LEVEL_16_AT_LATE_BUNCHED_HORIZON)
		val normal = SEEDS.map { measure(root, it, LEVEL_16_AT_LATE_BUNCHED_HORIZON) }
		val report =
			report(late, LEVEL_16_LATE_BUNCHED) + "\n" +
				lateBunchedReport(late, normal, reference) + "\n# Appendix: " +
				report(listOf(reference) + normal, LEVEL_16_AT_LATE_BUNCHED_HORIZON).removePrefix("# ")
		println(report)
		val out = File(LEVEL_16_LATE_BUNCHED.reportFile)
		out.parentFile.mkdirs()
		out.writeText(report)
		(late + normal + reference).forEach {
			assertThat(it.probe.planTicks.size, name = "${it.label}: planner calls seen").isGreaterThan(0)
		}
	}

	/** The run-JSON row of [run] that the side-by-side table shows. */
	private fun sideBySideCells(run: Measured): String {
		val r = run.snapshot.railwayOutcome
		val own = (r.trainsExited ?: 0) - (r.wrongExits ?: 0)
		return "${run.snapshot.endCause} | ${r.trainsExited} | $own | ${run.classABlind}/${run.classAFallback}/" +
			"${run.classB} | ${run.probe.stallWarns().size} | ${stopCause(run)} | ${r.stationTrackDeviations} | " +
			"${r.expiredHoldingCount}/${r.expiredTailCount}/${r.staleReleaseCount}"
	}

	/**
	 * Per train number of [run]: its admission second and its exit second. The number map comes from the loop's
	 * planned-entry log, not from a standing event: a train admitted but stalled at a home signal — the runs seeds
	 * 13 and 20 end by the 180 s stop exactly so — never stands on a station track, and it is exactly the train
	 * whose lateness the report must show.
	 */
	private fun timesOf(run: Measured): Map<Int, Pair<Double?, Double?>> {
		val admitted = run.journeys.filterIsInstance<TrainJourneyEvent.Admitted>().associate { it.trainId to it.time }
		val exited = run.journeys.filterIsInstance<TrainJourneyEvent.Exited>().associate { it.trainId to it.time }
		return run.entryNumbers.entries.associate { (id, number) -> number to (admitted[id] to exited[id]) }
	}

	private fun lateBunchedReport(
		late: List<Measured>,
		normal: List<Measured>,
		reference: Measured
	): String {
		val draws = SEEDS.associateWith { LateAndBunched(it).draw() }
		return drawsTable(draws) + sideBySideTable(late, normal) + delayTable(late, reference, draws)
	}

	private fun drawsTable(draws: Map<Long, LateAndBunched.Draw>): String =
		buildString {
			appendLine("## Draws per seed (Issue #1642, option B)")
			appendLine()
			appendLine("| seed | bunch (InOut: trains, added s) | late group (train: s) | long-late (train: s) |")
			appendLine("|---|---|---|---|")
			for ((seed, draw) in draws) {
				val bunch =
					draw.bunch?.let { "${it.entry}: ${it.trainNumbers.joinToString(",")} (+${it.addedSeconds.joinToString(",")})" }
						?: "no bunch"
				val group = draw.lateTrains.joinToString { "$it: ${draw.lateness.getValue(it)}" }
				appendLine("| $seed | $bunch | $group | ${draw.longLateTrain}: ${draw.lateness.getValue(draw.longLateTrain)} |")
			}
			appendLine()
			appendLine("Seeds with no valid bunch: ${draws.count { it.value.bunch == null }} of ${draws.size}")
			appendLine()
		}

	private fun sideBySideTable(
		late: List<Measured>,
		normal: List<Measured>
	): String =
		buildString {
			appendLine("## Side by side with the normal range of the level (same seeds, $LATE_BUNCHED_HORIZON s)")
			appendLine()
			appendLine(
				"| seed | late-bunched: end cause | exited | own | A blind/A fallback/B | WARN 60 s | errorStop | " +
					"deviations | expired holding/tail/stale | normal: end cause | exited | own | A blind/A fallback/B | " +
					"WARN 60 s | errorStop | deviations | expired holding/tail/stale |"
			)
			appendLine("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|")
			late.zip(normal).forEachIndexed { i, (l, n) ->
				appendLine("| ${SEEDS[i]} | ${sideBySideCells(l)} | ${sideBySideCells(n)} |")
			}
			appendLine()
		}

	private fun delayTable(
		late: List<Measured>,
		reference: Measured,
		draws: Map<Long, LateAndBunched.Draw>
	): String =
		buildString {
			appendLine("## Delay figures per train")
			appendLine()
			appendLine(
				"Drawn = the lateness the range drew; entry = the entry second after the spacing minus the planned " +
					"arrival; knock-on = entry - (max(0, planned + drawn) - planned) (the order-keeping and spacing of " +
					"#1590); admitted = the admission second minus the planned arrival; exit = the exit second minus the " +
					"exit second of the same train in the no-disturbance run at $LATE_BUNCHED_HORIZON s."
			)
			appendLine()
			val trains = PrahaPeakTimetable.Level.LEVEL_16.trains
			val referenceTimes = timesOf(reference)
			val summary = mutableListOf<String>()
			appendLine("| seed | train | drawn s | entry s | knock-on s | admitted s | exit s |")
			appendLine("|---|---|---|---|---|---|---|")
			late.forEachIndexed { i, run ->
				val seed = SEEDS[i]
				val draw = draws.getValue(seed)
				val entries = PlannedEntries.ofLateAndBunched(LateAndBunched(seed)).associateBy { it.number }
				val times = timesOf(run)
				val exitLateness = mutableListOf<Double>()
				var knockOnTotal = 0.0
				for (train in trains) {
					val planned = train.arrivalSecond
					val drawn = draw.lateness.getValue(train.number)
					val entry = entries.getValue(train.number).entrySecond - planned
					val knockOn = entries.getValue(train.number).entrySecond - maxOf(0.0, planned + drawn)
					knockOnTotal += knockOn
					val (admitted, exited) = times[train.number] ?: (null to null)
					val exit = exited?.let { e -> referenceTimes[train.number]?.second?.let { e - it } }
					exit?.let { exitLateness += it }
					appendLine(
						"| $seed | ${train.number} | $drawn | ${"%.0f".format(entry)} | ${"%.0f".format(knockOn)} | " +
							"${admitted?.let { "%.0f".format(it - planned) } ?: "-"} | ${exit?.let { "%.0f".format(it) } ?: "-"} |"
					)
				}
				summary +=
					"| $seed | ${"%.0f".format(knockOnTotal)} | ${exitLateness.maxOrNull()?.let { "%.0f".format(it) } ?: "-"} | " +
					"${if (exitLateness.isEmpty()) "-" else "%.0f".format(exitLateness.average())} |"
			}
			appendLine()
			appendLine("### Per seed")
			appendLine()
			appendLine("| seed | knock-on total s | exit lateness max s | exit lateness mean s |")
			appendLine("|---|---|---|---|")
			summary.forEach { appendLine(it) }
		}

	private fun measureLevel(
		root: Path,
		level: MeasuredLevel
	) {
		val runs =
			((if (level.withNoDisturbance) listOf<Long?>(null) else emptyList()) + SEEDS).map {
				measure(root, it, level)
			}
		val report = report(runs, level)
		println(report)
		val out = File(level.reportFile)
		out.parentFile.mkdirs()
		out.writeText(report)
		runs.forEach {
			assertThat(it.snapshot.example, name = "${it.label}: example").isEqualTo(level.example)
			assertThat(it.probe.planTicks.size, name = "${it.label}: planner calls seen").isGreaterThan(0)
		}
	}

	@Suppress("LongMethod", "CyclomaticComplexMethod")
	private fun report(
		runs: List<Measured>,
		level: MeasuredLevel
	): String =
		buildString {
			val trains = level.trains.toLong()
			appendLine("# ${level.title}: measurement")
			appendLine()
			val noDisturbance = if (level.withNoDisturbance) "no disturbance + " else ""
			appendLine(
				"Horizon ${level.horizon} s; ${runs.size} runs (${noDisturbance}seeds ${SEEDS.first()}..${SEEDS.last()})."
			)
			appendLine()
			appendLine("## Per run")
			appendLine()
			appendLine(
				"| run | end cause | entered | exited | own-InOut exits | A blind | A fallback | B | blockTransitions | " +
					"failedRes | deviations | expiredHolding | expiredTail | staleRelease | WARN 60 s | errorStop | " +
					"seed rule | wall s |"
			)
			appendLine("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|")
			for (run in runs) {
				val r = run.snapshot.railwayOutcome
				val ownExits = (r.trainsExited ?: 0) - (r.wrongExits ?: 0)
				val natural = run.snapshot.endCause == RunEndCause.NATURAL_COMPLETION
				val completes = natural && r.trainsEntered == trains && r.trainsExited == trains
				val seedRule = if (completes && run.classABlind == 0) "PASS" else "FAIL"
				appendLine(
					"| ${run.label} | ${run.snapshot.endCause} | ${r.trainsEntered} | ${r.trainsExited} | $ownExits | " +
						"${run.classABlind} | ${run.classAFallback} | ${run.classB} | ${r.blockTransitions} | " +
						"${r.failedReservations} | ${r.stationTrackDeviations} | ${r.expiredHoldingCount} | " +
						"${r.expiredTailCount} | ${r.staleReleaseCount} | ${run.probe.stallWarns().size} | " +
						"${stopCause(run)} | $seedRule | ${"%.1f".format(run.wallSeconds)} |"
				)
			}
			appendLine()
			appendLine("## Waits at signals (longest wait of a ready train, state `neither`)")
			appendLine()
			appendLine(
				"| run | longest at home signal | longest at departure signal | longest at entry InOut | longest queued |"
			)
			appendLine("|---|---|---|---|---|")
			for (run in runs) {
				val ready = run.probe.waits().filter { it.state == WaitState.NEITHER }
				val home = ready.filter { classify(it.location) == HOME }.maxByOrNull { it.length }
				val departure = ready.filter { classify(it.location) == DEPARTURE }.maxByOrNull { it.length }
				val entry = ready.filter { classify(it.location) == ENTRY }.maxByOrNull { it.length }
				val queued =
					run.probe
						.waits()
						.filter { it.state == WaitState.QUEUED }
						.maxByOrNull { it.length }
				appendLine("| ${run.label} | ${fmt(home)} | ${fmt(departure)} | ${fmt(entry)} | ${fmt(queued)} |")
			}
			appendLine()
			appendLine("## Every wait of 60 s or more")
			appendLine()
			appendLine(
				"| run | train (number; entry > exit) | place | kind | start s | length s | state | open at run end | " +
					"candidates at its last tick |"
			)
			appendLine("|---|---|---|---|---|---|---|---|---|")
			for (run in runs) {
				val numbers =
					run.snapshot.railwayOutcome.stationTrackUses
						.orEmpty()
						.associate { it.trainId to it.number }
				run.probe.waits().filter { it.length >= LONG_WAIT_SECONDS }.forEach {
					val journey = run.probe.journeys[it.trainId]?.let { (from, to) -> "$from > $to" } ?: "?"
					appendLine(
						"| ${run.label} | ${it.trainId} (${numbers[it.trainId] ?: "?"}; $journey) | ${it.location} | " +
							"${classify(it.location)} | ${"%.0f".format(it.start)} | ${"%.0f".format(it.length)} | " +
							"${it.state.label} | ${it.openAtRunEnd} | ${it.lastCandidates} |"
					)
				}
			}
			appendLine()
			appendLine("## 60 s stall WARNs and 180 s error stops (`Train.waitForPathOrReportStall`)")
			appendLine()
			for (run in runs) {
				(run.probe.stallWarns() + run.probe.stallErrorStops()).forEach {
					appendLine("- ${run.label} at ${it.simTime?.let { t -> "%.0f".format(t) } ?: "?"} s [${it.level}]: ${it.message}")
				}
			}
			appendLine()
			appendLine("## Deferred 180 s stops and stops at the hard bound (Issue #1675)")
			appendLine()
			for (run in runs) {
				(run.probe.stallDeferrals() + run.probe.boundStops()).forEach {
					appendLine("- ${run.label} at ${it.simTime?.let { t -> "%.0f".format(t) } ?: "?"} s [${it.level}]: ${it.message}")
				}
			}
			appendLine()
			appendLine("## Decisions of the rule dispatcher")
			appendLine()
			appendLine(
				"| run | planner calls | decisions | per tick p50 | per tick p95 | per tick max | ticks > 3 | " +
					"per active tick p50 | per active tick p95 | per minute p50 | per minute p95 | per minute max |"
			)
			appendLine("|---|---|---|---|---|---|---|---|---|---|---|---|")
			val allTicks = mutableListOf<Int>()
			val allMinutes = mutableListOf<Int>()
			for (run in runs) {
				val ticks = run.probe.decisionsPerTick()
				val active = ticks.filter { it > 0 }
				val minutes = run.probe.decisionsPerMinute()
				allTicks += ticks
				allMinutes += minutes
				appendLine(
					"| ${run.label} | ${ticks.size} | ${ticks.sum()} | ${p(ticks, P50)} | ${p(ticks, P95)} | " +
						"${ticks.maxOrNull()} | ${ticks.count { it > MAX_ACTIONS_PER_TICK }} | ${p(active, P50)} | " +
						"${p(active, P95)} | ${p(minutes, P50)} | ${p(minutes, P95)} | ${minutes.maxOrNull()} |"
				)
			}
			appendLine(
				"| all runs | ${allTicks.size} | ${allTicks.sum()} | ${p(allTicks, P50)} | ${p(allTicks, P95)} | " +
					"${allTicks.maxOrNull()} | ${allTicks.count { it > MAX_ACTIONS_PER_TICK }} | " +
					"${p(allTicks.filter { it > 0 }, P50)} | ${p(allTicks.filter { it > 0 }, P95)} | " +
					"${p(allMinutes, P50)} | ${p(allMinutes, P95)} | ${allMinutes.maxOrNull()} |"
			)
			val types = runs.flatMap { run -> run.probe.planTicks.flatMap { it.decisionTypes } }.groupingBy { it }.eachCount()
			appendLine()
			appendLine("Decision types over all runs: $types")
			appendLine()
			appendLine("Run JSON totals per run (emitted / rejections / apply failures):")
			runs.forEach {
				appendLine(
					"- ${it.label}: emitted ${it.snapshot.emittedByActionType}, rejections ${it.snapshot.rejectionsByCode}, " +
						"apply failures ${it.snapshot.applyFailuresByCode}, actions by author ${it.snapshot.actionsByAuthor}"
				)
			}
			appendLine()
			appendLine("## Idle-work trigger replayed (planner decision = command carried out)")
			appendLine()
			val levelBound = IdleWorkWatchdog.boundFor(DEFAULT_IDLE_BOUND, level.longestPlannedDwellSeconds)
			appendLine(
				"| run | actionable steps | longest idle s (ends at) | fires at bound $DEFAULT_IDLE_BOUND s | " +
					"fires at bound $levelBound s |"
			)
			appendLine("|---|---|---|---|---|")
			for (run in runs) {
				val low = run.probe.idleReplay(DEFAULT_IDLE_BOUND)
				val peak = run.probe.idleReplay(levelBound)
				appendLine(
					"| ${run.label} | ${run.probe.stepSamples.count { it.actionable }}/${run.probe.stepSamples.size} | " +
						"${"%.0f".format(low.longestIdleSeconds)} (${"%.0f".format(low.longestIdleEndsAt)}) | " +
						"${low.firesAt ?: "no"} | ${peak.firesAt ?: "no"} |"
				)
			}
			appendLine()
			appendLine("## Own-exit wait (`BlockInputObservation.destinationWaitSeconds`; reopen above 96 s)")
			appendLine()
			appendLine("| run | longest, any reading | longest, owner ready (not in its planned dwell) |")
			appendLine("|---|---|---|")
			for (run in runs) {
				val any = fmtOwnExit(run.probe.longestOwnExitWait())
				appendLine("| ${run.label} | $any | ${fmtOwnExit(run.probe.longestReadyOwnExitWait())} |")
			}
			appendLine()
			appendLine("## Station-track deviations")
			appendLine()
			for (run in runs) {
				val dev =
					run.snapshot.railwayOutcome.stationTrackUses
						.orEmpty()
						.filter { it.plannedTrack != it.usedTrack }
				val listed = dev.joinToString(prefix = " ") { "#${it.number} ${it.plannedTrack}->${it.usedTrack}" }
				appendLine("- ${run.label}: ${dev.size}${if (dev.isEmpty()) "" else listed}")
			}
			appendLine()
			appendLine("## Exit-bar figures")
			appendLine()
			val natural = runs.filter { it.snapshot.endCause == RunEndCause.NATURAL_COMPLETION }
			val ownExits =
				natural.map { (it.snapshot.railwayOutcome.trainsExited ?: 0) - (it.snapshot.railwayOutcome.wrongExits ?: 0) }
			val fewest = ownExits.minOrNull()
			appendLine(
				"Runs ended NATURAL_COMPLETION: ${natural.size} of ${runs.size}; own-InOut exits ${ownExits.joinToString()}"
			)
			val bar = fewest?.let { ceil(it / 2.0).toLong() } ?: "-"
			appendLine("Bar = ceil(${fewest ?: "-"} / 2) = $bar; horizon ${level.horizon} s")
		}

	/**
	 * The 180 s error stop of `Train.waitForPathOrReportStall` that ended [run], if one did: the error stop is not
	 * logged by the simulation package (the run ends with the event queue drained), so it is read from the run's
	 * end second, which lies 120 s after the train's 60 s WARN.
	 */
	private fun stoppingWarn(run: Measured): PrahaPeakControlRunProbe.LoggedLine? {
		if (run.snapshot.endCause == RunEndCause.NATURAL_COMPLETION) return null
		val end = run.snapshot.railwayOutcome.simulationSeconds ?: return null
		val horizonGap = OWNERSHIP_ERROR_HORIZON - OWNERSHIP_WARN_HORIZON
		return run.probe.stallWarns().lastOrNull { warn ->
			warn.simTime?.let { kotlin.math.abs(it + horizonGap - end) <= STOP_MATCH_TOLERANCE } == true
		}
	}

	private fun stopCause(run: Measured): String =
		stoppingWarn(run)?.let { "yes, at ${"%.0f".format(run.snapshot.railwayOutcome.simulationSeconds)} s" }
			?: run.probe
				.stallErrorStops()
				.size
				.toString()

	private fun fmtOwnExit(wait: PrahaPeakControlRunProbe.OwnExitWait?): String =
		wait?.let {
			"${"%.0f".format(it.waitSeconds)} s (${it.trainId} at ${it.signal} for ${it.destination}, " +
				"at ${"%.0f".format(it.simTime)} s${if (it.ownerDwelling) ", in its planned dwell" else ""})"
		} ?: "none"

	private fun fmt(wait: PrahaPeakControlRunProbe.Wait?): String =
		wait?.let {
			"${"%.0f".format(it.length)} s (${it.trainId} at ${it.location}, from ${"%.0f".format(it.start)} s)"
		} ?: "-"

	private fun p(
		values: List<Int>,
		percent: Double
	): Int = PrahaPeakControlRunProbe.percentile(values, percent)

	private fun classify(location: String): String =
		when {
			location.startsWith("queue at") -> QUEUE
			location.startsWith("entry InOut") -> ENTRY
			STATION_TRACK_SIGNAL.matches(location) -> DEPARTURE
			else -> HOME
		}

	private companion object {
		val PEAK =
			MeasuredLevel(
				"Praha peak control arm (#1591)",
				ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK,
				PrahaPeakTimetable.trains.size,
				PrahaPeakTimetable.longestPlannedDwellSeconds,
				"build/reports/peak-control-arm/measurements.md"
			) { prahaPeakTraffic(it ?: 0L, disturbanceOf(it)) }
		val LEVEL_16 =
			MeasuredLevel(
				"Praha 16-train level control arm (#1643)",
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16,
				PrahaPeakTimetable.Level.LEVEL_16.trains.size,
				PrahaPeakTimetable.Level.LEVEL_16.longestPlannedDwellSeconds,
				"build/reports/peak-control-arm/level16-measurements.md"
			) { prahaLevel16Traffic(it ?: 0L, disturbanceOf(it)) }

		/** Issue #1642: the late-and-bunched range of the 16-train level, at its 7200 s horizon, seeds only. */
		val LEVEL_16_LATE_BUNCHED =
			MeasuredLevel(
				"Praha 16-train level late-and-bunched control arm (#1642)",
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED,
				PrahaPeakTimetable.Level.LEVEL_16.trains.size,
				PrahaPeakTimetable.Level.LEVEL_16.longestPlannedDwellSeconds,
				"build/reports/peak-control-arm/level16-late-bunched-measurements.md",
				horizon = LATE_BUNCHED_HORIZON,
				withNoDisturbance = false
			) { prahaLevel16LateBunchedTraffic(checkNotNull(it)) }

		/** Issue #1642: the normal range of the 16-train level at the same 7200 s horizon, for the side-by-side. */
		val LEVEL_16_AT_LATE_BUNCHED_HORIZON = LEVEL_16.copy(horizon = LATE_BUNCHED_HORIZON)

		fun disturbanceOf(seed: Long?): ArrivalDisturbance =
			if (seed == null) ArrivalDisturbance.None else ArrivalDisturbance.Normal(seed)

		const val LATE_BUNCHED_HORIZON = "7200"
		const val PEAK_HORIZON = "5400"
		val SEEDS: List<Long> = (0L..29L).toList()
		const val LONG_WAIT_SECONDS = 60.0
		const val NANOS_PER_SECOND = 1e9
		const val P50 = 50.0
		const val P95 = 95.0
		const val MAX_ACTIONS_PER_TICK = 3
		const val DEFAULT_IDLE_BOUND = 300.0
		const val OWNERSHIP_WARN_HORIZON = 60.0
		const val OWNERSHIP_ERROR_HORIZON = 180.0
		const val STOP_MATCH_TOLERANCE = 2.5

		/** The named platform signals of the Station variant (`S2` to `S20`): the station-track signals. */
		val STATION_TRACK_SIGNAL = Regex("S\\d+")
		const val HOME = "home signal"
		const val DEPARTURE = "departure signal"
		const val ENTRY = "entry InOut"
		const val QUEUE = "queue"
	}
}
