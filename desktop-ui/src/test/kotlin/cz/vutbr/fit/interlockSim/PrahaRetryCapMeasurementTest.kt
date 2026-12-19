/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.7 (Issue #1645): the release and attempt measurement behind the retry-cap sizes.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.BlockEvent
import cz.vutbr.fit.interlockSim.context.navigation.onReservationExpired
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.util.currentSimulationTimeOrNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.test.get
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import cz.ksimulantenbande.kdisco.SimulationEvent as KDiscoSimulationEvent

/**
 * Issue #1645 Phase 1 measurement (manual, `heavy-test`): on the rule-based control arm of the peak, of the 16-train
 * level and of the late-and-bunched range, per run the total releases (the events that wake a release-driven retry:
 * `BlockReleased`, `OccupancyCleared`, `ReservationExpired`, `SwitchClaimsReleased`) and, per train, the entry
 * attempts of `InOutWorker`, the releases a train saw while its entry was refused, the capacity refusals of
 * `ShuntingLoop.approveQueuedTrain` and the no-path retries of `Train` (origin and mid-journey).
 */
@Tag("heavy-test")
class PrahaRetryCapMeasurementTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private class Capture : AppenderBase<ILoggingEvent>() {
		val lines = mutableListOf<Pair<Double, String>>()

		override fun append(event: ILoggingEvent) {
			lines += (currentSimulationTimeOrNull() ?: Double.NaN) to event.formattedMessage
		}
	}

	private data class Row(
		val label: String,
		val endCause: String,
		val releases: Map<String, Int>,
		val entryAttempts: Map<String, Int>,
		val releasesSeenWhileRefused: Map<String, Int>,
		val capacityRefusals: Map<String, Int>,
		val originNoPath: Map<String, Int>,
		val midNoPath: Map<String, Int>,
		val failedReservations: Long?,
		val recordedAttempts: Map<String, Long>?,
		val recordedCapHits: Int?
	) {
		val totalReleases: Int get() = releases.values.sum()
	}

	private fun run(
		root: Path,
		example: String,
		horizon: String,
		label: String,
		traffic: ExampleRegistry.LoopTraffic
	): Row {
		val runsRoot = Files.createDirectories(root.resolve("runs"))
		val seen = DefaultRunSnapshotStore(runsRoot).readAll(runsRoot).map { it.runId }.toSet()
		val previous = System.getProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
		System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, runsRoot.toString())
		val releaseTimes = mutableListOf<Double>()
		val releases = linkedMapOf("BlockReleased" to 0, "OccupancyCleared" to 0, "ReservationExpired" to 0)
		releases["SwitchClaimsReleased"] = 0
		val inOut = LoggerFactory.getLogger(IN_OUT_LOGGER) as Logger
		val sim = LoggerFactory.getLogger(SIM_PACKAGE) as Logger
		val capture = Capture()
		val inOutLevel = inOut.level
		capture.start()
		inOut.level = Level.DEBUG
		sim.addAppender(capture)
		try {
			val context =
				get<ExampleRegistry>().ruleBasedAgentShuntingLoopExample(
					get(),
					arrayOf("example", example, horizon),
					BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
					traffic
				) as DefaultSimulationContext

			fun count(key: String) {
				releases[key] = releases.getValue(key) + 1
				releaseTimes += currentSimulationTimeOrNull() ?: Double.NaN
			}
			context.onBlockEvent { event ->
				when (event) {
					is BlockEvent.BlockReleased -> count("BlockReleased")
					is BlockEvent.OccupancyCleared -> count("OccupancyCleared")
					else -> Unit
				}
			}
			context.onReservationExpired { count("ReservationExpired") }
			context.onSimulationEvent { event ->
				if (event is KDiscoSimulationEvent.Custom &&
					event.payload?.let { it::class.simpleName } == "SwitchClaimsReleased"
				) {
					count("SwitchClaimsReleased")
				}
			}
			get<Main>().runExampleContext(context, horizon.toDouble(), example)
		} finally {
			sim.detachAppender(capture)
			inOut.level = inOutLevel
			capture.stop()
			if (previous == null) {
				System.clearProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
			} else {
				System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, previous)
			}
		}
		val snapshot = DefaultRunSnapshotStore(runsRoot).readAll(runsRoot).single { it.runId !in seen }
		val attempts = mutableMapOf<String, Int>()
		val firstRefusal = mutableMapOf<String, Double>()
		val refusedSeen = mutableMapOf<String, Int>()
		val capacity = mutableMapOf<String, Int>()
		val origin = mutableMapOf<String, Int>()
		val mid = mutableMapOf<String, Int>()
		for ((time, line) in capture.lines) {
			SUCCESS.find(line)?.let {
				val t = it.groupValues[1]
				attempts.merge(t, 1, Int::plus)
				firstRefusal.remove(t)?.let { from ->
					refusedSeen.merge(t, releaseTimes.count { r -> r >= from && r <= time }, ::maxOf)
				}
			}
			(BLOCKED.find(line) ?: NON_CONTIGUOUS.find(line))?.let {
				val t = it.groupValues[1]
				attempts.merge(t, 1, Int::plus)
				firstRefusal.putIfAbsent(t, time)
			}
			CAPACITY.find(line)?.let { capacity.merge(it.groupValues[1], 1, Int::plus) }
			ORIGIN_NO_PATH.find(line)?.let { origin.merge(it.groupValues[1], 1, Int::plus) }
			MID_NO_PATH.find(line)?.let { mid.merge(it.groupValues[1], 1, Int::plus) }
		}
		val end = releaseTimes.maxOrNull() ?: 0.0
		firstRefusal.forEach { (t, from) -> refusedSeen.merge(t, releaseTimes.count { it >= from && it <= end }, ::maxOf) }
		return Row(
			label,
			snapshot.endCause.toString(),
			releases.toMap(),
			attempts,
			refusedSeen,
			capacity,
			origin,
			mid,
			snapshot.railwayOutcome.failedReservations,
			snapshot.railwayOutcome.entryAttemptsByTrain,
			snapshot.railwayOutcome.capHits?.size
		)
	}

	private fun report(
		title: String,
		rows: List<Row>
	): String =
		buildString {
			appendLine("## $title")
			appendLine()
			appendLine(
				"| run | end cause | releases (BR/OC/RE/SCR) | total | most entry attempts (train) | most releases " +
					"seen while refused (train) | most capacity refusals (train) | origin no-path | mid no-path | " +
					"failedReservations |"
			)
			appendLine("|---|---|---|---|---|---|---|---|---|---|")
			for (r in rows) {
				appendLine(
					"| ${r.label} | ${r.endCause} | ${r.releases.values.joinToString("/")} | ${r.totalReleases} | " +
						"${top(r.entryAttempts)} | ${top(r.releasesSeenWhileRefused)} | ${top(r.capacityRefusals)} | " +
						"${top(r.originNoPath)} | ${top(r.midNoPath)} | ${r.failedReservations} |"
				)
			}
			appendLine()
			appendLine(
				"Max total releases: ${rows.maxOf { it.totalReleases }} (${rows.maxBy { it.totalReleases }.label}); " +
					"max entry attempts per train: ${rows.maxOf { it.entryAttempts.values.maxOrNull() ?: 0 }}; " +
					"max releases seen while refused: " +
					"${rows.maxOf { it.releasesSeenWhileRefused.values.maxOrNull() ?: 0 }}; " +
					"max capacity refusals per train: ${rows.maxOf { it.capacityRefusals.values.maxOrNull() ?: 0 }}; " +
					"max origin no-path: ${rows.maxOf { it.originNoPath.values.maxOrNull() ?: 0 }}; " +
					"max mid no-path: ${rows.maxOf { it.midNoPath.values.maxOrNull() ?: 0 }}"
			)
			appendLine()
		}

	private fun top(m: Map<String, Int>): String = m.maxByOrNull { it.value }?.let { "${it.value} (${it.key})" } ?: "0"

	private fun level(
		root: Path,
		title: String,
		example: String,
		horizon: String,
		withNoDisturbance: Boolean,
		everyTrainEnters: Boolean,
		traffic: (Long?) -> ExampleRegistry.LoopTraffic
	): String {
		val labels = (if (withNoDisturbance) listOf<Long?>(null) else emptyList()) + SEEDS
		val rows = labels.map { run(root, example, horizon, it?.let { s -> "seed $s" } ?: "no disturbance", traffic(it)) }
		rows.forEach { row ->
			assertThat(row.totalReleases, name = row.label).isGreaterThan(0)
			// Issue #1645 (ruling test 7): the run record holds one attempt per entered train and no cap hit.
			val recorded = checkNotNull(row.recordedAttempts) { "${row.label}: entryAttemptsByTrain recorded" }
			assertThat(recorded.values.toSet(), name = "${row.label}: attempts per train")
				.isEqualTo(if (everyTrainEnters) setOf(1L) else recorded.values.filter { it <= 1L }.toSet())
			assertThat(row.recordedCapHits, name = "${row.label}: cap hits").isEqualTo(0)
		}
		return report(title, rows)
	}

	@Test
	@Timeout(value = 7200, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `measure releases and attempts on the three Praha control arms`(
		@TempDir root: Path
	) {
		val text =
			level(root, "Peak (#1591), 5400 s", ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK, "5400", true, true) {
				prahaPeakTraffic(it ?: 0L, disturbanceOf(it))
			} +
				level(root, "Level 16 (#1643), 5400 s", ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16, "5400", true, true) {
					prahaLevel16Traffic(it ?: 0L, disturbanceOf(it))
				} +
				level(
					root,
					"Level 16 late-and-bunched (#1642), 7200 s",
					ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED,
					"7200",
					false,
					false
				) { prahaLevel16LateBunchedTraffic(checkNotNull(it)) }
		println(text)
		val out = File("build/reports/retry-caps/measurements.md")
		out.parentFile.mkdirs()
		out.writeText(text)
	}

	private companion object {
		val SEEDS: List<Long> = (0L..29L).toList()
		const val SIM_PACKAGE = "cz.vutbr.fit.interlockSim.sim"
		const val IN_OUT_LOGGER = "cz.vutbr.fit.interlockSim.sim.InOutWorker"
		val SUCCESS = Regex("Path reserved successfully for train (.+?), ")
		val BLOCKED = Regex("path\\(s\\) blocked for train (.+?), will retry")
		val NON_CONTIGUOUS = Regex("non-contiguous.* for train (.+?) \\(")
		val CAPACITY = Regex("refusing to admit '(.+?)'")
		val ORIGIN_NO_PATH = Regex("Train (.+?): No topological path from origin InOut")
		val MID_NO_PATH = Regex("Train (.+?): navigation reports no usable path")

		fun disturbanceOf(seed: Long?): ArrivalDisturbance =
			if (seed == null) ArrivalDisturbance.None else ArrivalDisturbance.Normal(seed)
	}
}
