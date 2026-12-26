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
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.OrphanReservationSweeper
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.closedOllamaEndpointModule
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit
import kotlin.jvm.internal.CallableReference

/**
 * The orphan sweeper's deadline reaches the YOUR ROUTES block in the production order (Issue #1249 review, ruling
 * D3). The context's [KoogAgentFactory] is resolved before `ExampleRegistry.wireDispatcherAgent` publishes the
 * [OrphanReservationSweeper], so its `routeDeadlineSourceProvider` is read lazily at `createAgent` (the first plan).
 * On a built LLM example that read must give the published sweeper's `deadlineOf`, not `null`: a provider captured
 * at resolution would leave YOUR ROUTES with the kernel deadline alone.
 *
 * The examples are built, never run; the Ollama endpoint is the closed port (R51), so no model is reached. The
 * private provider is read by reflection, as `ArmEmergencyQueueWiringTest` reads its fields.
 */
class YourRoutesDeadlineWiringTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	override fun getOverrideModule(): Module = closedOllamaEndpointModule

	@ParameterizedTest(name = "{0}")
	@ValueSource(
		strings = [
			"createShuntingLoopAIExample:${ExampleNames.SHUNTING_LOOP_AI}",
			"createPrahaHlavniNadraziAIExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_AI}"
		]
	)
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `the agent factory's deadline source is the published sweeper's after the example is built`(example: String) {
		val (factoryMethod, exampleName) = example.split(":")
		val context =
			createExampleContext(get<ExampleRegistry>(), get<SimulationContextFactory>(), factoryMethod, exampleName)
		val sweeper = checkNotNull(context.scope.publishedOrNull<OrphanReservationSweeper>()) { "no sweeper" }
		val factory = context.scope.get<KoogAgentFactory>()

		val field = KoogAgentFactory::class.java.getDeclaredField("routeDeadlineSourceProvider")
		field.isAccessible = true
		val provider = field.get(factory) as Function0<*>
		val source = checkNotNull(provider.invoke()) { "no deadline source reaches the agent" }

		assertThat((source as CallableReference).boundReceiver, name = "the source's sweeper").isSameInstanceAs(sweeper)
	}
}
