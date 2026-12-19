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
import assertk.assertions.isNotSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.runWithItsDispatcher
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * Run identity by context on the rule-based arm (Issue #1585 PR 2, closing #1571 path 4): decisions the driver
 * handed over through the [DirectDecisionHandOff] and that were never drained used to be carried into the next run,
 * because the hand-off belonged to the loop, not to the run. Now the wiring builds one hand-off per context and one
 * context runs once (owner ruling R43): the next run's context has its own, empty hand-off, and when the first run's
 * dispatcher runtime stops, its hand-off refuses a late post, counts it and logs it. Lock-stepped runs, no timing.
 */
@Tag("integration-test")
@DisplayName("A direct hand-off belongs to its context and refuses a post once its run ended (#1585 / #1571)")
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class DirectHandOffRunIdentityTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun shuntingLoop(): SimulationContext =
		createExampleContextFromMap(
			get<ExampleRegistry>().examples,
			get<SimulationContextFactory>(),
			ExampleNames.SHUNTING_LOOP,
			END_TIME.toString()
		).tracked()

	@Test
	fun `a late post to the first run's hand-off is refused and the next run's hand-off carries nothing`() {
		val first = shuntingLoop()
		val firstHandOff = checkNotNull(first.scope.publishedOrNull<DirectDecisionHandOff>())
		first.runWithItsDispatcher()
		val refusedAtTheEnd = firstHandOff.refusedPosts

		val latePost = firstHandOff.postAll(listOf(HighLevelCommand.ApproveTrain("LATE")), ActionAuthor.RULE_BASED, "")
		val second = shuntingLoop()
		val secondHandOff = checkNotNull(second.scope.publishedOrNull<DirectDecisionHandOff>())

		assertThat(firstHandOff.isRunEnded, name = "first run's hand-off ended").isTrue()
		assertThat(latePost, name = "late post accepted").isFalse()
		assertThat(firstHandOff.refusedPosts - refusedAtTheEnd, name = "late posts refused").isEqualTo(1L)
		assertThat(secondHandOff, name = "second run's hand-off").isNotSameInstanceAs(firstHandOff)
		assertThat(secondHandOff.isRunEnded, name = "second run's hand-off ended before its run").isFalse()
		assertThat(secondHandOff.refusedPosts, name = "posts refused by the second hand-off").isEqualTo(0L)
		assertThat(secondHandOff.drain(), name = "carried into the second run").isEmpty()
		second.runWithItsDispatcher()
	}

	private companion object {
		const val END_TIME = 30L
	}
}
