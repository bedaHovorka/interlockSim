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
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import org.junit.jupiter.api.Test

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

	@Test
	fun `without a correlation map the hand-over still accepts and drains`() {
		val handOff = DirectDecisionHandOff()
		val decision = DispatchDecision.ApproveTrain("T1")

		assertThat(handOff.postAll(listOf(decision), ActionAuthor.RULE_BASED, "rule")).isTrue()

		assertThat(handOff.drain()).containsExactly(decision)
	}
}
