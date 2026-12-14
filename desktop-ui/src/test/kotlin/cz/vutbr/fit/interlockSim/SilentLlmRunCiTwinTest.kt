/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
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
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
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
 * The CI twin of a silent LLM run (Issue #1413). CI has no Ollama, so the real `shuntingLoopAI` wiring runs with a
 * scripted, silent agent: an agent factory that skips the Ollama warm-up and serves an agent that never emits. Every
 * cycle is therefore a real silent ending of the LLM runtime (mostly the empty plan, ending 3 of the
 * traffic-simulation-expert ruling), not an agent-creation exception; the exception and open-breaker endings are
 * covered by the adapter's unit tests (`KoogAgentPlanAdapterSilentEndingsTest`).
 *
 * With the rule fallback gone, nothing acts for the queued trains: no action by any author (the watchdog's own stop
 * is its one counted act, C14), the trains wait at their entry signals, every silent cycle is counted by its cause
 * (the causes sum to the cycles), and the run watchdog's idle-work trigger (#1485, trigger 2) ends the run with its
 * own end cause.
 */
class SilentLlmRunCiTwinTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private val silentAgent: KoogDispatchAgent =
		mockk<KoogDispatchAgent>(relaxUnitFun = true).also { coEvery { it.decideAsync(any()) } returns emptyList() }

	/** No warm-up and no Ollama call: the factory serves the silent agent at once; its wiring check passes. */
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

	private fun runSilently(root: Path): Pair<DispatcherRunSnapshot, ShuntingLoop> {
		val context =
			createExampleContext(
				get<ExampleRegistry>(),
				get<SimulationContextFactory>(),
				"createShuntingLoopAIExample",
				ExampleNames.SHUNTING_LOOP_AI,
				END_TIME.toInt().toString()
			).tracked()
		context.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(root))
		// Test speed only: the pacing controller stays the same instance, only faster on the wall clock. Its throttle
		// (the user's speed of a headless run, Issue #1618) is raised; the instant silent cycles pace nothing below it.
		val pacing = checkNotNull(context.scope.publishedOrNull<SimulationController>()) as PacingSimulationController
		(pacing.delegate as ThrottlingSimulationController).speedMultiplier = ThrottlingSimulationController.MAX_SPEED
		val loop = context.mainProcess as ShuntingLoop

		get<Main>().runExampleContext(context, END_TIME, ExampleNames.SHUNTING_LOOP_AI)

		return DefaultRunSnapshotStore(root).readAll(root).single() to loop
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `a silent LLM run acts on nothing, holds its trains and is ended by the idle-work trigger`(
		@TempDir root: Path
	) {
		val (snapshot, loop) = runSilently(root)

		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.DISPATCHER_IDLE)
		assertThat(snapshot.commandSource?.kind, name = "command source").isEqualTo(CommandSourceKind.LLM)
		// No action by any author; the watchdog's stop is its own one counted act.
		assertThat(snapshot.actionsByAuthor.filterValues { it != 0L }, name = "recorded actions")
			.isEqualTo(mapOf(ActionAuthor.WATCHDOG.name to 1L))
		assertThat(snapshot.unattributedApplies, name = "unattributed actions").isZero()
		// The trains wait at their entry signals: queued, none admitted, none left.
		assertThat(loop.getLatestObservation().queuedTrains, name = "queued trains").isNotEmpty()
		assertThat(loop.getMaxConcurrentTrains(), name = "trains ever admitted at once").isZero()
		assertThat(snapshot.railwayOutcome.trainsExited, name = "trains exited").isEqualTo(0L)
		// Every cycle was silent and is counted under exactly one cause.
		val causes = checkNotNull(snapshot.silentCyclesByCause) { "no silent-cycle counts" }
		assertThat(snapshot.totalTicks, name = "cycles").isGreaterThan(0L)
		assertThat(causes.values.sum(), name = "silent cycles by cause, summed").isEqualTo(snapshot.totalTicks)
		// Issue #1635: a finished answer without a tool call is NO_TOOL_CALL (the empty plan of #1413).
		assertThat(causes[SilentCycleCause.NO_TOOL_CALL.name], name = "answers without a tool call")
			.isNotNull()
			.isGreaterThan(0L)
		assertThat(causes[SilentCycleCause.TRANSPORT.name], name = "transport failures").isEqualTo(0L)
		assertThat(causes[SilentCycleCause.EXCEPTION.name], name = "exceptions").isEqualTo(0L)
		assertThat(causes[SilentCycleCause.BREAKER_OPEN.name], name = "breaker skips").isEqualTo(0L)
		assertThat(CleanRunRule.violations(snapshot), name = "why a silent run is not clean").isEqualTo(
			listOf(CleanRunRule.Violation.NOT_NATURAL_COMPLETION, CleanRunRule.Violation.COUNTED_AUTHOR_ACTED)
		)
	}

	private companion object {
		/** Long enough for the run to start, far shorter than [END_TIME]. */
		const val SHORT_IDLE_BOUND = 20.0
		const val END_TIME = 600.0
	}
}
