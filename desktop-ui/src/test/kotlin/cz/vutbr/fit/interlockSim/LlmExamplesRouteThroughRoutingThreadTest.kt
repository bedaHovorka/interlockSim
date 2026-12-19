/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): every LLM example served by wireDispatcherAgent has left the ActuatorCommandQueue.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.IdleWorkWatchdogStep
import cz.vutbr.fit.interlockSim.dispatcher.NoDecisionChannel
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.planner.MeasuringPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.CommandStreamCapture
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * "Nothing takes the old path" (Issue #1481; ADR part 1, "Named tests", row "R8 threaded stamps"): every LLM
 * example that `ExampleRegistry.wireDispatcherAgent` serves, console and GUI, routes its decisions through the
 * routing thread:
 *
 * - the actuator tools' poster is the context's [RoutingHandOff];
 * - the driver hands each cycle over to that hand-off;
 * - the applier drains the routed low-level queue of the published [RoutedPipeline], whose hand-off it is.
 *
 * - the driver's and the applier's decision channel is [NoDecisionChannel] (Issue #1620): nothing else is posted.
 *
 * The rule-based control arm keeps the inline path: no hand-off, no routed pipeline. The examples are built,
 * never run, so no model is needed.
 *
 * Renamed from `LlmExamplesLeaveActuatorCommandQueueTest` by Issue #1620, which removed the old queue: that no type
 * of its name comes back is pinned by `TickLoopFamilyRemovedTripwireTest` (`:dispatcher-agent`). Its "started
 * twice" case (#1585, R43) stays here as `a GUI LLM example's routing pipeline runs once and a second start throws`.
 */
class LlmExamplesRouteThroughRoutingThreadTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun build(
		factoryMethod: String,
		exampleName: String
	): DefaultSimulationContext =
		createExampleContext(get<ExampleRegistry>(), get<SimulationContextFactory>(), factoryMethod, exampleName)

	private fun Any.field(name: String): Any? {
		val field = javaClass.getDeclaredField(name)
		field.isAccessible = true
		return field.get(this)
	}

	private fun wiredApplier(context: DefaultSimulationContext): DispatchDecisionApplier {
		val wired = checkNotNull((context.mainProcess as ShuntingLoop).controlStepListener) { "no control step" }
		val listener = (wired as? IdleWorkWatchdogStep)?.delegate ?: wired
		val field =
			checkNotNull(
				listener.javaClass.declaredFields.firstOrNull {
					DispatchDecisionApplier::class.java.isAssignableFrom(it.type)
				}
			) { "the control step captures no applier" }
		field.isAccessible = true
		return field.get(listener) as DispatchDecisionApplier
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(
		strings = [
			"createShuntingLoopAIExample:${ExampleNames.SHUNTING_LOOP_AI}",
			"createShuntingLoopAIGuiExample:${ExampleNames.SHUNTING_LOOP_AI}",
			"createCervenyUjezdAIExample:${ExampleNames.CERVENY_UJEZD_AI}",
			"createCervenyUjezdAIGuiExample:${ExampleNames.CERVENY_UJEZD_AI}",
			"createPrahaHlavniNadraziAIExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_AI}",
			"createPrahaHlavniNadraziAIGuiExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_AI}",
			"createPrahaPeakAIExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI}",
			"createPrahaLevel16AIExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI}",
			"createPrahaLevel16LateBunchedAIExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI}"
		]
	)
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `an LLM example routes every decision through the routing thread`(example: String) {
		val (factoryMethod, exampleName) = example.split(":")
		val context = build(factoryMethod, exampleName)
		val scope = context.scope

		val pipeline = scope.publishedOrNull<RoutedPipeline>()
		assertThat(pipeline, name = "published routed pipeline").isNotNull()
		val handOff = scope.get<RoutingHandOff>()
		assertThat(checkNotNull(pipeline).handOff, name = "pipeline hand-off").isSameInstanceAs(handOff)
		assertThat(scope.get<KoogAgentFactory>().field("emissionPoster"), name = "actuator tools' poster")
			.isSameInstanceAs(handOff)
		val driver = checkNotNull(scope.publishedOrNull<AgentLoopDriver>())
		assertThat(driver.field("cycleHandOff"), name = "driver hand-off")
			.isSameInstanceAs(handOff)
		assertThat(driver.field("commandQueue"), name = "driver decision channel").isSameInstanceAs(NoDecisionChannel)
		val applier = wiredApplier(context)
		assertThat(applier.field("queue"), name = "applier decision channel").isSameInstanceAs(NoDecisionChannel)
		assertThat(applier.field("routed"), name = "applier routed path").isSameInstanceAs(pipeline)
		// The rebase seam of #1481 on #1480: the one executor the routed drain uses carries the switch reader.
		assertThat(checkNotNull(applier.field("commandExecutor")).field("switchConditions"), name = "switch reader")
			.isNotNull()
		// Issue #1482: the run records its command stream from the same pipeline, with the build's replay header.
		val capture = checkNotNull(scope.publishedOrNull<CommandStreamCapture>()) { "no command stream capture" }
		assertThat(capture.pipeline, name = "capture pipeline").isSameInstanceAs(pipeline)
		// Issue #1587: the live bound is the declared profile's; Issue #1590: plus the traffic's longest planned dwell.
		val registry = get<ExampleRegistry>()
		val traffic = checkNotNull(registry.replayTargetOf(exampleName, capture.header.seed)).second
		assertThat(capture.header, name = "replay header")
			.isEqualTo(
				registry.runningReplayHeaderOf(
					exampleName,
					capture.header.seed,
					effectiveIdleBoundSimSeconds(get<DispatcherModelProfile>(), traffic.longestPlannedDwellSeconds)
				)
			)
		// Fix round 2 of #1587 (Copilot thread FI, recommendation): the wiring consumes the profile's knobs — the
		// breaker of the published LLM planner and the action cap of the per-context SinkHolder are its values.
		val profile = scope.get<DispatcherModelProfile>()
		val adapter = checkNotNull(scope.publishedOrNull<MeasuringPlanAdapter>()) { "no LLM planner" }.inner
		assertThat(adapter.circuitBreaker.field("failureThreshold"), name = "the wired breaker threshold")
			.isEqualTo(profile.circuitBreakerFailureThreshold)
		assertThat(adapter.circuitBreaker.field("cooldownSeconds"), name = "the wired breaker cooldown")
			.isEqualTo(profile.circuitBreakerCooldownSeconds)
		assertThat(scope.get<SinkHolder>().maxActionsPerTick, name = "the wired action cap")
			.isEqualTo(profile.maxActionsPerTick)
	}

	/**
	 * The wiring closes the routing run at the context's run end (`closeRunsAtRunEnd`, Issue #1481 fix round 4):
	 * without it, the first control steps of a quick second run on the context could drain the first run's queue
	 * before the first run's driver thread noticed its end. The example runs for a few simulated seconds with its
	 * dispatcher runtime never started (Issue #1585: no host starts it here), so no model is needed and nothing but
	 * the run end can close the routing run.
	 */
	@ParameterizedTest(name = "{0}")
	@ValueSource(
		strings = [
			"createShuntingLoopAIExample:${ExampleNames.SHUNTING_LOOP_AI}",
			"createShuntingLoopAIGuiExample:${ExampleNames.SHUNTING_LOOP_AI}",
			"createCervenyUjezdAIExample:${ExampleNames.CERVENY_UJEZD_AI}",
			"createCervenyUjezdAIGuiExample:${ExampleNames.CERVENY_UJEZD_AI}",
			"createPrahaHlavniNadraziAIExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_AI}",
			"createPrahaHlavniNadraziAIGuiExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_AI}",
			"createPrahaPeakAIExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI}",
			"createPrahaLevel16AIExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI}",
			"createPrahaLevel16LateBunchedAIExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI}"
		]
	)
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `an LLM example closes its routing run at the end of its simulation run`(example: String) {
		val (factoryMethod, exampleName) = example.split(":")
		val context =
			createExampleContext(
				get<ExampleRegistry>(),
				get<SimulationContextFactory>(),
				factoryMethod,
				exampleName,
				endTime = SHORT_END_TIME
			)
		val pipeline = checkNotNull(context.scope.publishedOrNull<RoutedPipeline>())
		val run = pipeline.current

		assertThat(run.closed, name = "routing run closed before the run").isFalse()
		context.run()

		assertThat(run.closed, name = "routing run closed at the run end").isTrue()
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(
		strings = [
			"createShuntingLoopAIGuiExample:${ExampleNames.SHUNTING_LOOP_AI}",
			"createCervenyUjezdAIGuiExample:${ExampleNames.CERVENY_UJEZD_AI}",
			"createPrahaHlavniNadraziAIGuiExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_AI}"
		]
	)
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a GUI LLM example's routing pipeline runs once and a second start throws`(example: String) {
		// Issue #1585 (owner ruling R43; converted from "started twice ... gets a fresh routing run each time"):
		// one context runs once, so a GUI Start after Stop builds a fresh context, and the pipeline refuses a second
		// start instead of resetting its state.
		val (factoryMethod, exampleName) = example.split(":")
		val pipeline = checkNotNull(build(factoryMethod, exampleName).scope.publishedOrNull<RoutedPipeline>())

		val first = pipeline.start()
		try {
			assertThat(first.routingThread.isAlive, name = "the run's routing thread").isTrue()
			assertFailure { pipeline.start() }.isInstanceOf(IllegalStateException::class)
			assertThat(pipeline.current, name = "the pipeline's one run").isSameInstanceAs(first)
		} finally {
			pipeline.close()
		}
		assertThat(first.routingThread.isAlive, name = "routing thread after the close").isFalse()
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `the rule-based control arm keeps the inline path`() {
		val context = build("createShuntingLoopExample", ExampleNames.SHUNTING_LOOP)

		assertThat(context.scope.publishedOrNull<RoutedPipeline>(), name = "routed pipeline").isNull()
		val driver = checkNotNull(context.scope.publishedOrNull<AgentLoopDriver>())
		assertThat(driver.field("cycleHandOff"), name = "driver")
			.isNull()
		assertThat(wiredApplier(context).field("routed"), name = "applier routed path").isNull()
		assertThat(context.scope.publishedOrNull<CommandStreamCapture>(), name = "command stream capture").isNull()
	}

	private companion object {
		/** A few simulated seconds: enough for a run end. */
		const val SHORT_END_TIME = "4"
	}
}
