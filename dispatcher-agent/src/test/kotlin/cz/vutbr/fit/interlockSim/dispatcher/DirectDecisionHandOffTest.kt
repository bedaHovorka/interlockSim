/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import io.mockk.every
import io.mockk.spyk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * [DirectDecisionHandOff] (Issue #1483): the hand-over of the rule-based arms that replaced the
 * `ActuatorCommandQueue` on those arms. It always accepts, registers each decision in the correlation map before
 * it can be drained, and drains in post order.
 */
class DirectDecisionHandOffTest {
	@Test
	fun `posted decisions drain once, in post order, and are registered with their author and reason`() {
		val correlationMap = CommandCorrelationMap()
		val handOff = DirectDecisionHandOff(correlationMap)
		val first = DispatchDecision.ApproveTrain("T1")
		val second = DispatchDecision.ApproveTrain("T2")

		assertThat(handOff.postAll(listOf(first, second), ActionAuthor.RULE_BASED, "rule")).isTrue()

		assertThat(correlationMap.size(), name = "registered before the drain").isEqualTo(2)
		assertThat(handOff.drain()).containsExactly(first, second)
		assertThat(handOff.drain(), name = "a drained decision is not handed over twice").isEmpty()
		val correlated = correlationMap.correlate(first)
		assertThat(correlated).isNotNull()
		assertThat(correlated!!.author).isEqualTo(ActionAuthor.RULE_BASED)
		assertThat(correlated.reason).isEqualTo("rule")
	}

	@Test
	fun `an empty post is accepted and registers and hands over nothing`() {
		val correlationMap = CommandCorrelationMap()
		val handOff = DirectDecisionHandOff(correlationMap)

		assertThat(handOff.postAll(emptyList(), ActionAuthor.RULE_BASED, "idle")).isTrue()

		assertThat(correlationMap.size()).isEqualTo(0)
		assertThat(handOff.drain()).isEmpty()
	}

	/**
	 * kotlin-tech-lead Phase 4 F3: the run's end and a post are atomic against each other, as in `RoutingHandOff`. An
	 * end that arrives while a post is registering waits for that post, so no post is accepted after the run ended;
	 * the post that started first is accepted and drained, and the next one is refused and counted.
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	fun `an end that arrives during a post waits for it, and the next post is refused and counted`() {
		lateinit var handOff: DirectDecisionHandOff
		var endFinishedDuringThePost: Boolean? = null
		val correlationMap =
			spyk(CommandCorrelationMap()) {
				every { register(any(), any(), any()) } answers {
					val ender = Thread { handOff.endRun() }.apply { start() }
					ender.join(END_WAIT_MILLIS)
					endFinishedDuringThePost = !ender.isAlive
					callOriginal()
				}
			}
		handOff = DirectDecisionHandOff(correlationMap)
		val first = DispatchDecision.ApproveTrain("T1")

		assertThat(handOff.postAll(listOf(first), ActionAuthor.RULE_BASED, "rule"), name = "first post").isTrue()

		assertThat(endFinishedDuringThePost, name = "the end finished while the post was registering").isEqualTo(false)
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
		while (!handOff.isRunEnded && System.nanoTime() < deadline) Thread.sleep(1)
		assertThat(handOff.isRunEnded, name = "the run ended after the post").isTrue()
		assertThat(handOff.drain()).containsExactly(first)
		assertThat(handOff.postAll(listOf(first), ActionAuthor.RULE_BASED, "rule"), name = "later post").isFalse()
		assertThat(handOff.refusedPosts).isEqualTo(1L)
	}

	@Test
	fun `without a correlation map the hand-over still accepts and drains`() {
		val handOff = DirectDecisionHandOff()
		val decision = DispatchDecision.ApproveTrain("T1")

		assertThat(handOff.postAll(listOf(decision), ActionAuthor.RULE_BASED, "rule")).isTrue()

		assertThat(handOff.drain()).containsExactly(decision)
	}

	private companion object {
		/** How long the post waits for the end inside its registration: the end must not finish in it. */
		const val END_WAIT_MILLIS = 200L
	}
}
