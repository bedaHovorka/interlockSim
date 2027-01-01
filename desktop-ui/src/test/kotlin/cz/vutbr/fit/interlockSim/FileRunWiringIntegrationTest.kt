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
import assertk.assertions.containsMatch
import assertk.assertions.containsOnly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.EditingContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationPacing
import cz.vutbr.fit.interlockSim.context.navigation.BlockEvent
import cz.vutbr.fit.interlockSim.dispatcher.agentDriverLoopOrNull
import cz.vutbr.fit.interlockSim.exceptions.RouteSearchBudgetExceededException
import cz.vutbr.fit.interlockSim.gui.SimulationController
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.LayoutVariants
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * A layout from a file gets the rule-based dispatcher when it fits, and its reasons when it does not (Issue #1955).
 * Headless, through `Main.simulationContextOf`, the recipe of `simgui` and its Start again. The runs end on conditions;
 * the class timeout is a deadlock guard.
 */
@Tag("integration-test")
@DisplayName("A layout from a file runs with a dispatcher (#1955)")
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class FileRunWiringIntegrationTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private companion object {
		val LAYOUT_DIR = File("build/tmp/fileRunWiringTest")

		/** Past the 180 s stop of a run without a dispatcher. */
		const val PAST_THE_OLD_END = 250.0
		const val PAST_THE_ISSUE_1976_STOP = 500.0
		const val POLL_MILLIS = 5L
	}

	private val contexts = mutableListOf<DefaultSimulationContext>()

	@AfterEach
	fun closeContexts() {
		contexts.forEach { it.close() }
		LAYOUT_DIR.deleteRecursively()
	}

	private fun contextOf(xml: String): DefaultSimulationContext {
		val file = LayoutVariants.writeBelowWorkingDirectory(LAYOUT_DIR, "layout.xml", xml)
		val context = get<Main>().simulationContextOf(arrayOf("simgui", file.path)) as DefaultSimulationContext
		return context.also { contexts += it }
	}

	/** The context of [xml] before [FileRunWiring] prepared it. */
	private fun rawContextOf(xml: String): DefaultSimulationContext {
		val file = LayoutVariants.writeBelowWorkingDirectory(LAYOUT_DIR, "layout.xml", xml)
		val editing = get<Main>().createContext(arrayOf("simgui", file.path)) as EditingContext
		return (get<SimulationContextFactory>().createContext(editing) as DefaultSimulationContext).also { contexts += it }
	}

	private fun findingsOf(context: DefaultSimulationContext): FileRunFindings = checkNotNull(fileRunFindingsOf(context))

	private fun loopOf(context: DefaultSimulationContext): ShuntingLoop = checkNotNull(context.mainProcess) as ShuntingLoop

	/** What a run showed: the InOuts trains left at, and every double ownership of a block. */
	private class Observed {
		val exitedAt: MutableSet<String> = ConcurrentHashMap.newKeySet()
		val doubleOwners: MutableList<String> = Collections.synchronizedList(mutableListOf())
		var simTime = 0.0
		var failure: Throwable? = null
	}

	/** Runs [context] on the GUI's controller until [enough] or its own end, then stops it. */
	private fun run(
		context: DefaultSimulationContext,
		enough: (Observed) -> Boolean
	): Observed {
		val observed = Observed()
		val owner = mutableMapOf<Any, String>()
		context.onBlockEvent { event ->
			when (event) {
				is BlockEvent.BlockReserved -> {
					val before = owner.put(event.block, event.trainId)
					if (before != null && before != event.trainId) {
						observed.doubleOwners += "${event.block.name}: $before, ${event.trainId}"
					}
				}

				is BlockEvent.BlockReleased -> {
					owner.remove(event.block)
				}

				else -> {
				}
			}
		}
		val loop = loopOf(context)
		val destinations = mutableMapOf<String, String>()
		val controller = SimulationController().apply { setSpeed(SimulationPacing.MAX_SPEED) }
		controller.start(context)
		try {
			while (controller.runner != null && !enough(observed)) {
				val snapshot = loop.getLatestObservation().snapshot
				observed.simTime = snapshot.simTime
				val present = snapshot.trainPerceptions.associate { it.trainId to it.destinationInOutName }
				(destinations.keys - present.keys).forEach { observed.exitedAt += destinations.remove(it).orEmpty() }
				destinations += present
				Thread.sleep(POLL_MILLIS)
			}
		} finally {
			controller.stop()
			while (controller.runner != null) Thread.sleep(POLL_MILLIS)
		}
		observed.failure = controller.lastRunEnd?.failure
		assertThat(loop.getWrongOutClassA() + loop.getWrongOutClassB(), name = "trains at a wrong exit").isEqualTo(0)
		return observed
	}

	@Test
	fun `vyhybna from a file passes 250 s, trains leave at both ends and no block has two owners`() {
		val context = contextOf(LayoutVariants.vyhybna())
		assertThat(findingsOf(context).noDispatcherReasons, name = "reasons").isEmpty()
		assertThat(context.scope.agentDriverLoopOrNull(), name = "dispatcher").isNotNull()

		val observed = run(context) { it.simTime > PAST_THE_OLD_END && it.exitedAt.size == 2 }

		assertThat(observed.simTime, name = "simulated seconds").isGreaterThan(PAST_THE_OLD_END)
		assertThat(observed.exitedAt, name = "InOuts that trains left at").containsOnly("A", "B")
		assertThat(observed.doubleOwners, name = "blocks with two owners").isEmpty()
		assertThat(observed.failure, name = "failure").isNull()
	}

	@Test
	fun `a second context of the same file runs too, as Start again builds it`() {
		repeat(2) {
			val observed = run(contextOf(LayoutVariants.vyhybna())) { it.exitedAt.isNotEmpty() }
			assertThat(observed.exitedAt.size, name = "InOuts that trains left at").isGreaterThan(0)
		}
	}

	@Test
	fun `a layout that does not fit gives its reasons and no dispatcher`() {
		val context = contextOf(LayoutVariants.fixture("station-home-signal-facing-away.xml"))

		assertThat(findingsOf(context).noDispatcherReasons.first(), name = "first reason").contains("zA")
		assertThat(context.scope.agentDriverLoopOrNull(), name = "dispatcher").isNull()
		assertThat(context.mainProcess is ShuntingLoop, name = "runs a ShuntingLoop").isEqualTo(false)
	}

	@Test
	fun `a station track shorter than a train is not counted`() {
		assertThat(loopOf(contextOf(LayoutVariants.trackLengths(k1 = 100.0, k2 = 30.0))).stationCapacity).isEqualTo(1)
		assertThat(loopOf(contextOf(LayoutVariants.vyhybna())).stationCapacity).isEqualTo(2)
	}

	@Test
	fun `a layout with only short station tracks names each pair`() {
		val reasons = findingsOf(contextOf(LayoutVariants.trackLengths(k1 = 5.0, k2 = 5.0))).noDispatcherReasons

		assertThat(reasons.size, name = "reasons, one per direction").isEqualTo(2)
		assertThat(reasons.first()).contains("long enough for a train of 40 m")
	}

	@Test
	fun `a station track that no route reaches is not counted`() {
		assertThat(loopOf(contextOf(LayoutVariants.withDeadEndTrack())).stationCapacity).isEqualTo(2)
	}

	@Test
	fun `a run from a file has no end time, so its entry queues are limited`() {
		val loop = loopOf(contextOf(LayoutVariants.vyhybna()))

		assertThat(loop.maxQueuedTrainsPerEntry, name = "queue limit per entry").isEqualTo(3)
	}

	@Test
	fun `two signals with one name are a reason`() {
		val context = contextOf(LayoutVariants.vyhybna().replace("name=\"zB\"", "name=\"zA\""))

		assertThat(findingsOf(context).noDispatcherReasons.single(), name = "reason").contains("the name 'zA' is used by 2")
	}

	@Test
	fun `a layout without a route between its sides gives a reason, not an exception in the run`() {
		val context = contextOf(LayoutVariants.withoutThroughRoute())

		assertThat(findingsOf(context).noDispatcherReasons.single()).contains("no route was found")
	}

	@Test
	fun `a check that throws is a reason or a notice, and the wiring does not fail`() {
		val context = rawContextOf(LayoutVariants.vyhybna())

		FileRunWiring
			.wire(
				context,
				get<ExampleRegistry>(),
				{ throw RouteSearchBudgetExceededException("A", "B", 10, 11) },
				{ error("no crossing view") }
			)

		assertThat(findingsOf(context).noDispatcherReasons.single(), name = "reason")
			.contains("the layout could not be checked: Route search from A to B ran over its node budget")
		assertThat(findingsOf(context).notices.single(), name = "notice")
			.isEqualTo(
				"The check for crossing tracks failed, so this layout can have crossings without protection: no crossing view"
			)
		assertThat(context.scope.agentDriverLoopOrNull(), name = "dispatcher").isNull()
	}

	@Test
	fun `crossing tracks give a notice each, and the run has a dispatcher`() {
		val findings = findingsOf(contextOf(LayoutVariants.cervenyUjezd()))

		assertThat(findings.noDispatcherReasons, name = "reasons").isEmpty()
		assertThat(findings.notices.size, name = "notices").isGreaterThan(0)
		assertThat(findings.notices.distinct().size, name = "each crossing once").isEqualTo(findings.notices.size)
		assertThat(findings.notices.first()).contains("without a common switch")
	}

	@Test
	fun `the Praha station from a file fits`() {
		val context = contextOf(LayoutVariants.prahaStation())

		assertThat(findingsOf(context).noDispatcherReasons, name = "reasons").isEmpty()
		assertThat(
			run(context) {
				it.exitedAt.isNotEmpty()
			}.exitedAt.size,
			name = "InOuts that trains left at"
		).isGreaterThan(0)
	}

	@Test
	fun `two loops in series run, and trains leave at both ends`() {
		val context = contextOf(LayoutVariants.twoLoopsInSeries())
		assertThat(findingsOf(context).noDispatcherReasons, name = "reasons").isEmpty()

		val observed = run(context) { it.simTime > PAST_THE_OLD_END && it.exitedAt.size == 2 }

		assertThat(observed.exitedAt, name = "InOuts that trains left at").containsOnly("A", "B")
		assertThat(observed.doubleOwners, name = "blocks with two owners").isEmpty()
		assertThat(observed.failure, name = "failure").isNull()
	}

	@Test
	fun `a train that waits long for a moving train does not end the run`() {
		// Issue #1976: on this layout the run stopped at 293 s, while a train crossed the long track between the loops.
		val context = contextOf(LayoutVariants.twoLoopsInSeries(linkMetres = 1500.0))

		val observed = run(context) { it.simTime > PAST_THE_ISSUE_1976_STOP && it.exitedAt.size == 2 }

		assertThat(observed.failure, name = "failure").isNull()
		assertThat(observed.exitedAt, name = "InOuts that trains left at").containsOnly("A", "B")
		assertThat(observed.doubleOwners, name = "blocks with two owners").isEmpty()
	}

	@Test
	fun `a run without a dispatcher starts, and its stop names the train and the signal`() {
		val context = contextOf(LayoutVariants.fixture("station-home-signal-facing-away.xml"))
		val controller = SimulationController().apply { setSpeed(SimulationPacing.MAX_SPEED) }

		controller.start(context)
		while (controller.runner != null) Thread.sleep(POLL_MILLIS)

		val message =
			generateSequence<Throwable>(controller.lastRunEnd?.failure) { it.cause }.joinToString(" ") { it.message.orEmpty() }
		assertThat(message).containsMatch(Regex("""\S+: no route extension at '[^']+'"""))
	}
}
