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
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.context.ThrottlingSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.PacingSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.LastRefusalBoard
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.WaitingTrain
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.gui.DispatcherControlPanel
import cz.vutbr.fit.interlockSim.gui.DispatcherDockRefresher
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.loadKoinModules
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.test.get
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/**
 * The last refusal per waiting train on the production wiring (Issue #1937). The LLM example runs with a scripted agent
 * (no Ollama call), so no train gets a route.
 */
@DisplayName("ExampleRegistry feeds the last refusal of each waiting train (#1937)")
class LastRefusalWiringTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	/** The approved trains on the network that waited, seen at the agent's cycles: a run removes its trains at its end. */
	private val waitedOnTheNetwork = ConcurrentHashMap.newKeySet<String>()

	/** The first train of the run. Its number is not fixed: train numbers go on over all runs of one JVM. */
	@Volatile
	private var firstTrain: String? = null

	/**
	 * The waiting trains at the end of a run whose agent answers each cycle with [command] for the first train.
	 * [beforeRun] gets the wired context; the run closes its scope at the end.
	 */
	private fun waitingAfterRunOf(
		root: Path,
		beforeRun: (DefaultSimulationContext) -> Unit = {},
		command: (String) -> HighLevelCommand?
	): List<WaitingTrain> {
		val agent = mockk<KoogDispatchAgent>(relaxUnitFun = true)
		var sample = {}
		coEvery { agent.decideAsync(any()) } answers {
			sample()
			listOfNotNull(firstTrain?.let(command))
		}
		val factory = mockk<KoogAgentFactory>()
		coEvery { factory.createAgent(any()) } returns agent
		every { factory.checkWiring(any()) } just Runs
		loadKoinModules(
			module {
				single<DispatcherRunConfig> { DispatcherRunConfig(idleBoundSimSeconds = IDLE_BOUND) }
				scope<DefaultSimulationContext> { scoped<KoogAgentFactory> { factory } }
			}
		)
		val context =
			createExampleContext(
				get<ExampleRegistry>(),
				get<SimulationContextFactory>(),
				"createShuntingLoopAIExample",
				ExampleNames.SHUNTING_LOOP_AI,
				END_TIME.toInt().toString()
			).tracked()
		context.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(root))
		val controller = context.scope.publishedOrNull<SimulationController>()
		(((controller as? PacingSimulationController)?.delegate ?: controller) as? ThrottlingSimulationController)
			?.speedMultiplier = ThrottlingSimulationController.MAX_SPEED
		val board = context.scope.get<LastRefusalBoard>()
		val loop = checkNotNull(context.mainProcess as? ShuntingLoop)
		sample = {
			val queued = loop.latestDispatchLoopSnapshot().queuedTrains.map { it.trainId }
			if (firstTrain == null) firstTrain = queued.firstOrNull()
			waitedOnTheNetwork += board.waitingTrains().orEmpty().map { it.trainId } - queued.toSet()
		}
		beforeRun(context)
		get<Main>().runExampleContext(context, END_TIME, ExampleNames.SHUNTING_LOOP_AI)
		return checkNotNull(board.waitingTrains())
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a request that the run refuses reaches the board`(
		@TempDir root: Path
	) {
		// The refusal needs a request the run refuses: on SHUNTING_LOOP_AI the zB->B request is refused for as long
		// as the layout stays as drawn. If a layout change made the request grantable, the exact-list assert below fails.
		val waiting = waitingAfterRunOf(root) { HighLevelCommand.RequestRoute(it, "zB", "B") }

		assertThat(waiting.filter { it.refusal != null }.map { it.trainId }, name = "trains with a refusal")
			.isEqualTo(listOf(firstTrain))
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a train that nobody asks for waits without a refusal`(
		@TempDir root: Path
	) {
		val waiting = waitingAfterRunOf(root) { null }

		assertThat(waiting, name = "waiting trains").isNotEmpty()
		assertThat(waiting.filter { it.refusal != null }, name = "refusals").isEmpty()
	}

	/** An admitted train without a route stands at the entry signal: it left the queue and still waits. */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a train that stands at a signal at stop waits`(
		@TempDir root: Path
	) {
		waitingAfterRunOf(root) { HighLevelCommand.ApproveTrain(it) }

		assertThat(waitedOnTheNetwork, name = "trains that waited on the network").contains(checkNotNull(firstTrain))
	}

	/** `DispatcherDockRefresher.start` is the only production seam from the scoped board to the dock; a dropped
	 * argument there would read as "Waiting: not shown for this run" with no other failing test (Issue #1937 review). */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `the dock refresher hands the scoped board to the panel`(
		@TempDir root: Path
	) {
		val panel = DispatcherControlPanel()
		val refresher = DispatcherDockRefresher(panel)
		val connect = { context: DefaultSimulationContext -> SwingUtilities.invokeAndWait { refresher.start(context) } }

		waitingAfterRunOf(root, connect) { HighLevelCommand.RequestRoute(it, "zB", "B") }
		SwingUtilities.invokeAndWait { refresher.stop() }

		assertThat(panel.waitingLines.filter { "refused" in it }, name = "dock lines with a refusal")
			.isEqualTo(listOf("$firstTrain: refused: origin not at train position (needs a new decision)"))
	}

	private companion object {
		/** Long enough for the run to start, far shorter than [END_TIME]. */
		const val IDLE_BOUND = 20.0
		const val END_TIME = 600.0
	}
}
