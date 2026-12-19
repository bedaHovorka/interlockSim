/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.di

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThan
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.AgentDriverLoop
import cz.vutbr.fit.interlockSim.dispatcher.AgentDriverLoopHolder
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.DecisionPoster
import cz.vutbr.fit.interlockSim.dispatcher.DecisionSource
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.RunHandOff
import cz.vutbr.fit.interlockSim.dispatcher.di.dispatcherAgentModule
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingInbox
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingRun
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingThread
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.koin.core.annotation.KoinInternalApi
import org.koin.core.definition.Kind
import org.koin.core.module.Module
import kotlin.reflect.KClass

/**
 * Run identity by context (Issue #1585 PR 2, closing #1571): no `single` of the application's Koin modules holds a
 * hand-off, a driver loop, a routing run or the dispatcher runtime. Each of them belongs to one context (scoped, or
 * built once by the wiring), and one context runs once (owner ruling R43), so a `single` would carry one run's
 * state into the next context: the run identity would be lost without any run token to notice.
 *
 * A definition is flagged when its declared type (primary or secondary) is one of the per-run types, a subtype of
 * one, or a supertype of one (a `single<DecisionPoster>` could hold a hand-off). It reads the declared types only:
 * a `single<Any>` that returns a hand-off would slip past it; code review still applies.
 */
@OptIn(KoinInternalApi::class)
@DisplayName("No Koin single holds a hand-off, a driver loop or a routing run (tripwire, #1585 / #1571)")
class NoSingleHoldsARunArchitectureTest {
	private val perRunTypes: List<KClass<*>> =
		listOf(
			RunHandOff::class,
			DecisionPoster::class,
			DecisionSource::class,
			DirectDecisionHandOff::class,
			AgentDriverLoop::class,
			AgentDriverLoopHolder::class,
			AgentLoopDriver::class,
			DispatcherRuntime::class,
			RoutedPipeline::class,
			RoutingRun::class,
			RoutingThread::class,
			RoutingInbox::class
		)

	private val applicationModules: List<Module> =
		listOf(interlockSimModule, guiModule, animationModule, windowLayoutModule)

	private fun singletonTypes(): Map<String, List<KClass<*>>> =
		flatten(applicationModules)
			.flatMap { module -> module.mappings.values }
			.map { it.beanDefinition }
			.filter { it.kind == Kind.Singleton }
			.distinct()
			.associate { definition ->
				definition.toString() to listOf(definition.primaryType) + definition.secondaryTypes
			}

	private fun flatten(modules: List<Module>): Set<Module> {
		val seen = linkedSetOf<Module>()
		val pending = ArrayDeque(modules)
		while (pending.isNotEmpty()) {
			val next = pending.removeFirst()
			if (seen.add(next)) pending.addAll(next.includedModules)
		}
		return seen
	}

	private fun holdsARun(type: KClass<*>): Boolean =
		type != Any::class &&
			perRunTypes.any { it.java.isAssignableFrom(type.java) || type.java.isAssignableFrom(it.java) }

	@Test
	fun `the scan sees the dispatcher module and its singletons`() {
		assertThat(flatten(applicationModules).contains(dispatcherAgentModule), name = "dispatcher module").isTrue()
		assertThat(singletonTypes().size, name = "singletons scanned").isGreaterThan(0)
	}

	@Test
	fun `no singleton holds a hand-off, a driver loop, a routing run or the runtime`() {
		val offending = singletonTypes().filterValues { types -> types.any(::holdsARun) }

		assertThat(offending, name = "singletons of per-run types").isEmpty()
	}

	@Test
	fun `the check flags a per-run type, its supertype and its subtype`() {
		assertThat(holdsARun(DecisionPoster::class), name = "supertype of a hand-off").isTrue()
		assertThat(holdsARun(RoutedPipeline::class), name = "routed pipeline").isTrue()
		assertThat(
			holdsARun(RoutingHandOff::class),
			name = "routing hand-off"
		).isTrue()
		assertThat(!holdsARun(Any::class) && !holdsARun(String::class), name = "unrelated types").isTrue()
	}
}
