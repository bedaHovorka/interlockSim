/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): ADR part 1 requirement 2, a pre-check is not the verdict; the commit refusal reaches the LLM.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import ai.koog.agents.core.agent.AIAgent
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgentImpl
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch

/**
 * `CommitRefusalInNextObservationTest` of ADR part 1 ("Named tests", requirement 2): a tool pre-check passes at
 * the cycle's snapshot O, the command goes through the routing thread and is refused at its drain D, and the
 * refusal line appears in the observation of the next cycle, which is what the LLM reads. N, D and K are never
 * shown to the LLM.
 */
@Tag("integration-test")
class CommitRefusalInNextObservationTest {
	@Test
	fun `a command that passed its pre-check at O is refused at D and the refusal is in the next observation`() {
		val translated = CountDownLatch(1)
		val release = CountDownLatch(1)
		val hooks =
			object : RoutingThreadHooks {
				override fun beforePost(batch: LowLevelBatch) {
					translated.countDown()
					check(RoutingHarness.await(release)) { "the test never released the routing thread" }
				}
			}
		RoutingHarness(hooks).use { harness ->
			harness.step()
			val observedAtO = DispatchLoopSnapshot.EMPTY.copy(tick = harness.tick)
			assertThat(
				CommandTranslator.preCheck(observedAtO, RouteTable.EMPTY, HighLevelCommand.ApproveTrain("T1")),
				name = "pre-check at O"
			).isNull()

			harness.handOver("T1")
			assertThat(RoutingHarness.await(translated), name = "translated").isTrue()
			repeat(LowLevelDrain.STALENESS_BOUND_STEPS + 1) { harness.step() }
			release.countDown()
			assertThat(harness.awaitPosted(), name = "posted").isTrue()
			harness.step()
			assertThat(harness.admitted, name = "admitted").isEmpty()

			val prompts = mutableListOf<String>()
			val aiAgent = mockk<AIAgent<String, String>>()
			coEvery { aiAgent.run(any(), null) } answers {
				prompts.add(firstArg())
				"done"
			}
			val agent = KoogDispatchAgentImpl(aiAgent, outcomeFeed = harness.outcomes)
			runBlocking { agent.decideAsync(emptyObservation()) }

			assertThat(prompts).hasSize(1)
			val prompt = prompts.single()
			assertThat(prompt).contains("approve_train for \"T1\": REFUSED (STALE_SNAPSHOT, REPLAN)")
			val line = prompt.lines().single { "STALE_SNAPSHOT" in it }
			assertThat(line, name = "the refusal line").doesNotContain("tick")
		}
	}

	private fun emptyObservation(): DispatchObservation =
		DispatchObservation(
			snapshot = SimulationSnapshot.EMPTY,
			unapprovedTrains = emptyList(),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)
}
