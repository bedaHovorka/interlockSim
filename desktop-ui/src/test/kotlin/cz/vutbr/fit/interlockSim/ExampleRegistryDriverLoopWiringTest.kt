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
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.AgentDriverLoop
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.DefaultSnapshotSignal
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.IdleWorkWatchdogStep
import cz.vutbr.fit.interlockSim.dispatcher.agentDriverLoopOrNull
import cz.vutbr.fit.interlockSim.dispatcher.agents.StationCapacity
import cz.vutbr.fit.interlockSim.dispatcher.dispatcherRuntimeOrNull
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * Wiring regression test for the supervised dispatcher driver loop
 * (Issue #847 round 4, finding R4-2).
 *
 * Round 3's run 1 logged its last planner summary at `simTime=216.0s, totalCycles=10` and then went
 * quiet, while the run carried on to 600.9 s and exited 0. The mechanism: the driver action was a
 * bare `while (loop.isSimActive()) { driver.runCycle() }` on a daemon thread with no
 * uncaught-exception handler, so one escaped exception ended the dispatcher without ending — or even
 * marking — the run.
 *
 * Two things have to hold for that to be impossible to miss again, and both are wiring properties
 * that a unit test of [AgentDriverLoop] alone cannot establish:
 *
 * 1. the production driver action is the supervised loop, not a bare `while`;
 * 2. the loop and the snapshot signal are reachable from the context scope, so the end-of-run
 *    summary can report cycles, failures and coalesced ticks.
 *
 * The "built, fully tested, never wired" failure mode is the one this code path keeps producing —
 * `ActionValidator`, `DispatchTickLoop` and `PausedClockTickBudget` were all fully tested and never
 * constructed in production (the last two removed by Issue #1620), and round 1's entire defect was a
 * `ThrottlingSimulationController`
 * built but never reached. A unit test proving [AgentDriverLoop] behaves correctly proves nothing
 * about whether the run uses it.
 *
 * Since Issue #1032 this file also pins the driver's post-plan liveness wiring: [AgentLoopDriver]
 * must poll the loop's own `isSimActive` flag, not its `always-active` constructor default.
 *
 * Builds the example reflectively, as [ExampleRegistryOrphanSweeperWiringTest] does. No Ollama is
 * required: `KoogAgentPlanAdapter` construction performs no network I/O and this test never runs the
 * simulation.
 *
 * @since Issue #847 (round 4)
 */
@DisplayName("ExampleRegistry wires a supervised driver loop that cannot die silently")
class ExampleRegistryDriverLoopWiringTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun createShuntingLoopAIContext(): DefaultSimulationContext {
		val registry = get<ExampleRegistry>()
		return createExampleContext(
			registry,
			get<SimulationContextFactory>(),
			"createShuntingLoopAIExample",
			ExampleNames.SHUNTING_LOOP_AI,
			"60"
		)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("the supervised driver loop is installed in the context scope")
	fun driverLoopIsReachableFromTheScope() {
		val context = createShuntingLoopAIContext()

		assertThat(context.scope.agentDriverLoopOrNull()).isNotNull()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("the snapshot signal is declared in scope so coalesced ticks can be reported")
	fun snapshotSignalIsReachableFromTheScope() {
		val context = createShuntingLoopAIContext()

		assertThat(context.scope.publishedOrNull<DefaultSnapshotSignal>()).isNotNull()
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("the per-tick control step signals the driver, and the signal counts the tick")
	fun controlStepSignalsTheDriver() {
		val context = createShuntingLoopAIContext()
		val loop = context.mainProcess as ShuntingLoop
		val signal = checkNotNull(context.scope.publishedOrNull<DefaultSnapshotSignal>())
		val before = signal.signalCount

		checkNotNull(loop.controlStepListener) { "no ControlStepListener was wired" }.onControlStep()

		assertThat(signal.signalCount).isGreaterThanOrEqualTo(before + 1)
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("the loop's admission cap is declared in scope for the agent's prompt (#1155)")
	fun stationCapacityIsDeclaredFromTheLoop() {
		val context = createShuntingLoopAIContext()
		val loop = context.mainProcess as ShuntingLoop

		assertThat(context.scope.publishedOrNull<StationCapacity>()?.value).isEqualTo(loop.stationCapacity)
	}

	/**
	 * Issue #1155: the apply-time admission gate must use the station's own capacity, not the
	 * vyhybna-derived default — [ExampleRegistry] passes `maxConcurrentTrains = loop.stationCapacity`
	 * to the [DispatchDecisionApplier]. The applier itself is not declared in the scope, so the wired
	 * instance is reached the way [driverLivenessProbeIsWiredToTheLoop] reaches private wiring: the
	 * [ShuntingLoop.controlStepListener] lambda captures it, and the capture field's type identifies
	 * it. The private `maxConcurrentTrains` field is read by reflection — the exact value the
	 * applier's cap check (`activeTrainCountProvider() >= maxConcurrentTrains`) consults.
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("the wired applier's admission-gate cap is the loop's station capacity, not the default (#1155)")
	fun applierAdmissionGateIsWiredFromTheLoopCapacity() {
		val context = createShuntingLoopAIContext()
		val loop = context.mainProcess as ShuntingLoop
		val wired = checkNotNull(loop.controlStepListener) { "no ControlStepListener was wired" }
		// Issue #1485: an LLM example's step is wrapped in the idle-work trigger; the applier sits in its delegate.
		val listener = (wired as? IdleWorkWatchdogStep)?.delegate ?: wired

		val applierField =
			listener.javaClass.declaredFields.firstOrNull { field ->
				DispatchDecisionApplier::class.java.isAssignableFrom(field.type)
			}
		checkNotNull(applierField) { "the wired ControlStepListener captures no DispatchDecisionApplier" }
		applierField.isAccessible = true
		val applier =
			checkNotNull(applierField.get(listener) as? DispatchDecisionApplier) {
				"the captured applier instance is absent"
			}

		val capField = DispatchDecisionApplier::class.java.getDeclaredField("maxConcurrentTrains")
		capField.isAccessible = true
		assertThat(capField.getInt(applier), "wired applier's maxConcurrentTrains")
			.isEqualTo(loop.stationCapacity)
	}

	/**
	 * Issue #1627: the apply-time cap refusal delegates to the loop's gate Start side
	 * ([ShuntingLoop.recordCapacityRefusedEntry]), so a full-station `approve_train` the applier refuses
	 * first still opens the run record's refused-entry wait. The wired applier's callback must be
	 * non-null; the applier is reached the way [applierAdmissionGateIsWiredFromTheLoopCapacity] reaches it.
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("the wired applier's apply-time refusal callback delegates to the loop (#1627)")
	fun applierRefusalCallbackIsWiredFromTheLoop() {
		val context = createShuntingLoopAIContext()
		val loop = context.mainProcess as ShuntingLoop
		val wired = checkNotNull(loop.controlStepListener) { "no ControlStepListener was wired" }
		// Issue #1485: an LLM example's step is wrapped in the idle-work trigger; the applier sits in its delegate.
		val listener = (wired as? IdleWorkWatchdogStep)?.delegate ?: wired

		val applierField =
			listener.javaClass.declaredFields.firstOrNull { field ->
				DispatchDecisionApplier::class.java.isAssignableFrom(field.type)
			}
		checkNotNull(applierField) { "the wired ControlStepListener captures no DispatchDecisionApplier" }
		applierField.isAccessible = true
		val applier =
			checkNotNull(applierField.get(listener) as? DispatchDecisionApplier) {
				"the captured applier instance is absent"
			}

		// Issue #1923: the applier hands the callback to its cap check, the one reader of it.
		val guardField = DispatchDecisionApplier::class.java.getDeclaredField("liveCapGuard")
		guardField.isAccessible = true
		val guard = guardField.get(applier)
		val callbackField = guard.javaClass.getDeclaredField("onApplyTimeCapacityRefusal")
		callbackField.isAccessible = true
		assertThat(callbackField.get(guard), "a wired applier delegates its refusal to the loop").isNotNull()
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("a freshly built example has run no cycles and recorded no failures")
	fun freshLoopHasCleanCounters() {
		val context = createShuntingLoopAIContext()
		val driverLoop = checkNotNull(context.scope.agentDriverLoopOrNull())

		assertThat(driverLoop.cycleCount, "cycleCount").isEqualTo(0L)
		assertThat(driverLoop.failureCount, "failureCount").isEqualTo(0)
		assertThat(driverLoop.stoppedByFailures, "stoppedByFailures").isFalse()
	}

	/**
	 * Issue #1032: the driver's post-plan guard only works if the predicate passed at the
	 * construction site is the loop's real flag. The predicate is private, so read it the way
	 * this file family already reaches private wiring (same Java-reflection idiom as
	 * [createExampleContext]).
	 *
	 * Before the first run the loop's flag is `false`, so a correctly wired probe answers
	 * `false`. The constructor default is `{ true }`: dropping `isSimActive = loop::isSimActive`
	 * in `ExampleRegistry` reverts to that default and flips this test red.
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("the driver's post-plan liveness probe is the loop's own flag (#1032)")
	fun driverLivenessProbeIsWiredToTheLoop() {
		val context = createShuntingLoopAIContext().tracked()
		val driver = checkNotNull(context.scope.publishedOrNull<AgentLoopDriver>())

		val probeField = AgentLoopDriver::class.java.getDeclaredField("isSimActive")
		probeField.isAccessible = true

		@Suppress("UNCHECKED_CAST")
		val probe = probeField.get(driver) as () -> Boolean

		assertThat(probe(), "driver isSimActive probe before the first run").isFalse()
	}

	/**
	 * Issue #1585: the wiring creates the context's [DispatcherRuntime] itself (the scoped instance, never a first
	 * `get` from a host thread) and publishes it for the hosts; it is not started before a host runs the context.
	 * The LLM arm and the lock-stepped rule-based arm both run the same runtime.
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	@DisplayName("the wiring creates and publishes the context's dispatcher runtime, not started (#1585)")
	fun dispatcherRuntimeIsCreatedAndPublishedByTheWiring() {
		val contexts =
			listOf(
				createShuntingLoopAIContext().tracked(),
				createExampleContext(
					get<ExampleRegistry>(),
					get<SimulationContextFactory>(),
					"createShuntingLoopExample",
					ExampleNames.SHUNTING_LOOP,
					"60"
				).tracked()
			)

		for (context in contexts) {
			val runtime = checkNotNull(context.scope.dispatcherRuntimeOrNull()) { "no runtime published" }
			assertThat(runtime, "published runtime").isSameInstanceAs(context.scope.get<DispatcherRuntime>())
			assertThat(runtime.isActive, "runtime flag before the run").isFalse()
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("the V1 LLM arm's driver has no settled-observation gate (#1833)")
	fun settledPictureGateIsNotWiredOnV1() {
		val context = createShuntingLoopAIContext()

		assertThat(context.scope.publishedOrNull<AgentLoopDriver>()?.settledPicture, "V1 gate").isNull()
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("the V2 LLM arm's driver waits for the settled observation (#1833)")
	fun settledPictureGateIsWiredOnV2() {
		val previous = System.getProperty(PROFILE_PROPERTY)
		System.setProperty(PROFILE_PROPERTY, "thinkingcap-qwen-dispatcher")
		try {
			// The profile is a Koin single: set the property before the first context of this Koin instance.
			val driver = checkNotNull(createShuntingLoopAIContext().scope.publishedOrNull<AgentLoopDriver>())

			assertThat(driver.settledPicture, "V2 gate").isNotNull()
		} finally {
			if (previous == null) System.clearProperty(PROFILE_PROPERTY) else System.setProperty(PROFILE_PROPERTY, previous)
		}
	}

	private companion object {
		const val PROFILE_PROPERTY = "interlocksim.dispatcher.profile"
	}
}
