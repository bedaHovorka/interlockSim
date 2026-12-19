/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isZero
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.context.ThrottlingSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.PacingSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.planner.CleanRunRule
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSourceKind
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.loadKoinModules
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.test.get
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The SP6 wired proof on the `cervenyUjezdAI` wiring (Issue #1616, SP6.8): the CI twin of #1413
 * ([SilentLlmRunCiTwinTest]) runs `shuntingLoopAI`; this one runs the station the SP6 campaign runs. The real
 * `cervenyUjezdAI` wiring gets a silent scripted agent (no Ollama call, no warm-up): no action by any author, the
 * trains held at STOP, every silent cycle counted by cause, trigger 2 of the #1485 run watchdog (a short idle bound in
 * simulated seconds) ends the run with `DISPATCHER_IDLE`, the run JSON is written and the run is not clean. The run
 * JSON holds the R40 count, with no episode: nothing moved.
 */
@Tag("integration-test")
class SilentCervenyUjezdAiCiTwinTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private val silentAgent: KoogDispatchAgent =
		mockk<KoogDispatchAgent>(relaxUnitFun = true).also { coEvery { it.decideAsync(any()) } returns emptyList() }

	private val silentAgentFactory: KoogAgentFactory =
		mockk<KoogAgentFactory>().also {
			coEvery { it.createAgent(any()) } returns silentAgent
			every { it.checkWiring(any()) } just Runs
		}

	@BeforeEach
	fun overrideTheAgentAndTheIdleBound() {
		loadKoinModules(
			module {
				single<DispatcherRunConfig> { DispatcherRunConfig(idleBoundSimSeconds = SHORT_IDLE_BOUND) }
				scope<DefaultSimulationContext> {
					scoped<KoogAgentFactory> { silentAgentFactory }
				}
			}
		)
	}

	private data class SilentRun(
		val snapshot: DispatcherRunSnapshot,
		val loop: ShuntingLoop,
		val context: DefaultSimulationContext
	)

	private fun runSilently(root: Path): SilentRun {
		val context =
			createExampleContext(
				get<ExampleRegistry>(),
				get<SimulationContextFactory>(),
				"createCervenyUjezdAIExample",
				ExampleNames.CERVENY_UJEZD_AI,
				END_TIME.toInt().toString()
			).tracked()
		context.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(root))
		// Test speed only: the pacing controller's throttle is raised; the instant silent cycles pace nothing below it.
		val pacing = checkNotNull(context.scope.publishedOrNull<SimulationController>()) as PacingSimulationController
		(pacing.delegate as ThrottlingSimulationController).speedMultiplier = ThrottlingSimulationController.MAX_SPEED
		val loop = context.mainProcess as ShuntingLoop

		get<Main>().runExampleContext(context, END_TIME, ExampleNames.CERVENY_UJEZD_AI)

		return SilentRun(DefaultRunSnapshotStore(root).readAll(root).single(), loop, context)
	}

	@Test
	@Timeout(value = 180, unit = TimeUnit.SECONDS)
	fun `a silent cervenyUjezdAI run acts on nothing and holds its trains at STOP until the idle-work trigger ends it`(
		@TempDir root: Path
	) {
		val (snapshot, loop, context) = runSilently(root)

		assertThat(snapshot.example, name = "example").isEqualTo(ExampleNames.CERVENY_UJEZD_AI)
		assertThat(snapshot.commandSource?.kind, name = "command source").isEqualTo(CommandSourceKind.LLM)
		// Trigger 2 of the #1485 run watchdog ends the run with its own end cause.
		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.DISPATCHER_IDLE)
		// No action by any author; the watchdog's stop is its own one counted act.
		assertThat(snapshot.actionsByAuthor.filterValues { it != 0L }, name = "recorded actions")
			.isEqualTo(mapOf(ActionAuthor.WATCHDOG.name to 1L))
		assertThat(snapshot.unattributedApplies, name = "unattributed actions").isZero()
		// The trains wait at their entry signals, held at STOP: none admitted, none left, no signal cleared.
		assertThat(loop.getLatestObservation().queuedTrains, name = "queued trains").isNotEmpty()
		assertThat(loop.getMaxConcurrentTrains(), name = "trains ever admitted at once").isZero()
		assertThat(snapshot.railwayOutcome.trainsExited, name = "trains exited").isEqualTo(0L)
		assertThat(
			context.cellsOfType<DynamicRailSemaphore>().filter { it.signal.isAllowing() }.map { it.name },
			name = "signals not at STOP"
		).isEmpty()
		// Every cycle was silent and is counted under exactly one cause.
		val causes = checkNotNull(snapshot.silentCyclesByCause) { "no silent-cycle counts" }
		assertThat(snapshot.totalTicks, name = "cycles").isGreaterThan(0L)
		assertThat(causes.values.sum(), name = "silent cycles by cause, summed").isEqualTo(snapshot.totalTicks)
		// The run JSON was written (read back above) and the run is not clean.
		assertThat(CleanRunRule.violations(snapshot), name = "why a silent run is not clean").isEqualTo(
			listOf(CleanRunRule.Violation.NOT_NATURAL_COMPLETION, CleanRunRule.Violation.COUNTED_AUTHOR_ACTED)
		)
		// Issue #1616: the run JSON holds the R40 count; no train moved, so no episode.
		val overlaps = snapshot.railwayOutcome.conflictOverlaps
		assertThat(overlaps, name = "R40 count").isNotNull()
		assertThat(checkNotNull(overlaps).anyEpisode, name = "an R40 episode").isFalse()
	}

	private companion object {
		/** Long enough for the run to start, far shorter than [END_TIME]. */
		const val SHORT_IDLE_BOUND = 20.0
		const val END_TIME = 600.0
	}
}
