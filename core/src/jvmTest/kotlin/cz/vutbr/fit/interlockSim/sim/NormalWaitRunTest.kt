/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Issue #1976: a run does not stop on a normal wait.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.hasSize
import assertk.assertions.isBetween
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.FirstTrainOwnershipConflict
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NavigationDecoratingContext
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.component.get
import org.slf4j.LoggerFactory

/**
 * Whole runs under the rule of Issue #1976, with the synchronous rule-based dispatcher on `vyhybna.xml` with a long
 * entry block at A: a train bound for A waits in the station as long as another train crosses that block.
 */
@Tag("integration-test")
@DisplayName("A run does not stop on a normal wait (Issue #1976)")
class NormalWaitRunTest : KoinTestBase() {
	private class Run(
		val loop: ShuntingLoop,
		val endTime: Double?,
		val errors: List<Throwable>,
		val warnings: List<String>,
		val longestWait: Double
	) {
		val firstStallWarning: String get() = warnings.first { "still waiting at" in it }
	}

	private fun run(
		entryBlockMetres: Double,
		endTime: Long,
		deferral: Boolean = true,
		stallFirstTrain: Boolean = false
	): Run {
		val xml = NetworkResources.vyhybnaWithEntryBlockA(entryBlockMetres)
		val context = CommonTestFixtures.parseSimulationContext(xml, get()).tracked()
		context.getInOuts()
		val errors = mutableListOf<Throwable>()
		val realNavigation = context.getRoutingServices().getTrainNavigationService()
		val navigation =
			if (stallFirstTrain) FirstTrainOwnershipConflict(realNavigation).navigation else realNavigation
		val env = NavigationDecoratingContext(context, navigation) { errors += it }
		val loop = ShuntingLoop(env, endTime)
		if (deferral) loop.installStallDeferral()
		wireSynchronousDispatcher(env, loop)
		val waits = WaitLengths(loop)
		val dispatcherStep = loop.controlStepListener
		loop.controlStepListener =
			ControlStepListener {
				waits.sample()
				dispatcherStep?.onControlStep()
			}
		context.setMainProcess(loop)
		val logger = LoggerFactory.getLogger(Train::class.java) as Logger
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		logger.addAppender(appender)
		try {
			context.run()
		} finally {
			logger.detachAppender(appender)
		}
		val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
		return Run(loop, context.lastRunEndTime, errors, warnings, waits.longest)
	}

	/** The longest time one train stood in a path wait, sampled at each control step. */
	private class WaitLengths(
		private val loop: ShuntingLoop
	) {
		private val since = mutableMapOf<String, Double>()
		var longest = 0.0
			private set

		fun sample() {
			val now = currentSimulationTime()
			val waiting = loop.getApprovedTrains().filter { it.frontStand == FrontStand.PATH_WAIT }.map { it.name }
			since.keys.retainAll(waiting.toSet())
			waiting.forEach { longest = maxOf(longest, now - since.getOrPut(it) { now }) }
		}
	}

	@Test
	fun `a train that waits over 180 s for a moving train leaves, and the run goes on`() {
		val run = run(LONG_BLOCK, END_TIME)

		assertThat(run.errors, name = "error stops").isEmpty()
		assertThat(run.longestWait, name = "longest wait").isGreaterThan(200.0)
		assertThat(run.endTime, name = "end").isNotNull().isGreaterThan(END_TIME - CONTROL_STEP)
		assertThat(run.loop.getTrainsExited(), name = "trains that left").isGreaterThan(2)
		assertThat(run.firstStallWarning, name = "the first stall WARN")
			.contains("the run stops only if no train ahead can clear its route, or if a free route is not set")
	}

	@Test
	fun `without the deferral the same run stops after 180 s`() {
		val run = run(LONG_BLOCK, END_TIME, deferral = false)

		assertThat(
			run.errors
				.single()
				.message
				.orEmpty(),
			name = "error stop"
		).contains("after 180 s of waiting")
		assertThat(run.firstStallWarning, name = "the first stall WARN").contains("the run stops after 180 s")
	}

	@Test
	fun `normal waits over 600 s write one warning in the whole run`() {
		val run = run(VERY_LONG_BLOCK, VERY_LONG_END_TIME)

		assertThat(run.errors, name = "error stops").isEmpty()
		assertThat(run.longestWait, name = "longest wait").isGreaterThan(600.0)
		assertThat(run.loop.getTrainsExited(), name = "trains that left").isGreaterThan(2)
		val longWaitWarnings = run.warnings.filter { "normal wait" in it }
		assertThat(longWaitWarnings, name = "WARNs about a long normal wait").hasSize(1)
		assertThat(longWaitWarnings.single(), name = "WARN").contains("has waited 600 s of simulated time")
	}

	@Test
	fun `a free route that nobody sets stops the run at 180 s, and the error says so`() {
		val run = run(SHORT_BLOCK, END_TIME, stallFirstTrain = true)

		val error = run.errors.single()
		val details = checkNotNull((error as SimulationException).getObject()) as StandstillDetails
		assertThat(error.message.orEmpty(), name = "message").contains("The train holds track it cannot leave.")
		assertThat(error.message.orEmpty(), name = "message").contains("A route is free, but it is not set.")
		assertThat(details.waitedSeconds, name = "waited").isBetween(180, 182)
		assertThat(details.routeFree, name = "a route was free").isEqualTo(true)
		assertThat(details.atEntry, name = "at the entry").isEqualTo(false)
		assertThat(error.message.orEmpty(), name = "message names the train").contains(details.train)
		assertThat(error.message.orEmpty(), name = "message names the place").contains(details.place)
	}

	private companion object {
		const val SHORT_BLOCK = 100.0
		const val LONG_BLOCK = 4000.0
		const val VERY_LONG_BLOCK = 15_000.0
		const val END_TIME = 2000L
		const val VERY_LONG_END_TIME = 6000L
		const val CONTROL_STEP = 2.0
	}
}
