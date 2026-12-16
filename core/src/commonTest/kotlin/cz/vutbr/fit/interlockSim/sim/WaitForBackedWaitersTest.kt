/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.11 (Issue #1675): the backed waiters of the stall deferral.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.containsOnly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import kotlin.test.Test

/**
 * Pins [WaitForGraph.backedWaiters] (Issue #1675): the least fixed point over the waiters, OR over a waiter's
 * candidate routes and AND over the blockers of one route. A route is a backing route when it has a blocker and every
 * blocker progresses on its own or is backed itself. A route with no blocker backs nothing, a standing train that is
 * neither progressing nor a recorded waiter backs nothing, and a held waiter is never backed.
 *
 * `p` and `q` progress on their own; `s` stands and is no recorded waiter.
 */
class WaitForBackedWaitersTest {
	/** One waiter with its routes, each route given as the trains that block it. */
	private fun graph(vararg waiters: Pair<String, List<Set<String>>>): WaitForGraph =
		WaitForGraph().also { g ->
			waiters.forEach { (waiter, routes) -> routes.forEach { g.addRoute(waiter, it) } }
		}

	@Test
	fun waiterBlockedByAProgressingTrainIsBackedByIt() {
		val backed = graph("a" to listOf(setOf("p"))).backedWaiters(progressing = setOf("p"))

		assertThat(backed, name = "backed waiters").isEqualTo(mapOf("a" to "p"))
	}

	@Test
	fun backingRunsThroughAChainOfWaiters() {
		val backed =
			graph("c" to listOf(setOf("b")), "b" to listOf(setOf("a")), "a" to listOf(setOf("p")))
				.backedWaiters(progressing = setOf("p"))

		assertThat(backed, name = "backed waiters, each with the progressing train at the end of its chain")
			.isEqualTo(mapOf("a" to "p", "b" to "p", "c" to "p"))
	}

	@Test
	fun oneBackingRouteIsEnough() {
		val backed = graph("a" to listOf(setOf("s"), setOf("p"))).backedWaiters(progressing = setOf("p"))

		assertThat(backed.keys, name = "backed waiters").containsOnly("a")
	}

	@Test
	fun everyBlockerOfARouteMustProgress() {
		val backed = graph("a" to listOf(setOf("p", "s"))).backedWaiters(progressing = setOf("p"))

		assertThat(backed, name = "backed waiters").isEmpty()
	}

	@Test
	fun everyBlockerProgressingBacksTheRoute() {
		val backed = graph("a" to listOf(setOf("p", "q"))).backedWaiters(progressing = setOf("p", "q"))

		assertThat(backed.keys, name = "backed waiters").containsOnly("a")
	}

	@Test
	fun standingNonWaiterBacksNothing() {
		val backed = graph("a" to listOf(setOf("s")), "b" to listOf(setOf("a"))).backedWaiters(progressing = setOf("p"))

		assertThat(backed, name = "backed waiters").isEmpty()
	}

	@Test
	fun freeRouteBacksNothing() {
		val backed = graph("a" to listOf(emptySet())).backedWaiters(progressing = setOf("p"))

		assertThat(backed, name = "backed waiters").isEmpty()
	}

	@Test
	fun routeBlockedOnlyByTheWaiterItselfBacksNothing() {
		val backed = graph("a" to listOf(setOf("a"))).backedWaiters(progressing = setOf("a"))

		assertThat(backed, name = "backed waiters").isEmpty()
	}

	@Test
	fun cycleOfWaitersIsNeverBacked() {
		val backed = graph("a" to listOf(setOf("b")), "b" to listOf(setOf("a"))).backedWaiters(progressing = setOf("p"))

		assertThat(backed, name = "backed waiters").isEmpty()
	}

	@Test
	fun heldWaiterIsNeverBackedAndBacksNothing() {
		val backed =
			graph("h" to listOf(setOf("p")), "a" to listOf(setOf("h")))
				.backedWaiters(progressing = setOf("p"), held = setOf("h"))

		assertThat(backed, name = "backed waiters").isEmpty()
	}

	@Test
	fun heldTrainNamedAsProgressingStillBacksNothing() {
		val backed = graph("a" to listOf(setOf("h"))).backedWaiters(progressing = setOf("h"), held = setOf("h"))

		assertThat(backed, name = "backed waiters").isEmpty()
	}
}
