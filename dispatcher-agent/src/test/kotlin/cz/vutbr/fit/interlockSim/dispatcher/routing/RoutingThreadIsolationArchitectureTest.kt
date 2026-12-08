/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): part (d) of TranslatorIsolationArchitectureTest, the routing-thread class.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.RouteFinder
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.TopologyNavigator
import cz.vutbr.fit.interlockSim.ports.DispatchLoopActuatorPort
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType

/**
 * Part (d) of `TranslatorIsolationArchitectureTest` (ADR part 1, "Named tests"; the `:core` jvmTest holds parts
 * (a) to (c)): the routing-thread class holds none of the types through which the translator could reach live
 * state. The check reads the constructor-parameter and field types of [RoutingThread] and, transitively, of
 * every class of this package it holds (the hand-off, the ledger, the hooks, the snapshot source), with every
 * generic argument, and fails on any type that is or extends one of the six forbidden types.
 */
class RoutingThreadIsolationArchitectureTest {
	private val forbidden: List<Class<*>> =
		listOf(
			PathReservationService::class.java,
			TopologyNavigator::class.java,
			RouteFinder::class.java,
			SimulationContext::class.java,
			NetworkActuatorPort::class.java,
			DispatchLoopActuatorPort::class.java
		)

	private fun rawClasses(type: Type): List<Class<*>> =
		when (type) {
			is Class<*> -> listOf(type)
			is ParameterizedType -> rawClasses(type.rawType) + type.actualTypeArguments.flatMap(::rawClasses)
			is WildcardType -> (type.upperBounds + type.lowerBounds).flatMap(::rawClasses)
			else -> emptyList()
		}

	private fun heldTypes(cls: Class<*>): List<Pair<String, Class<*>>> {
		val fields =
			cls.declaredFields
				.filterNot { Modifier.isStatic(it.modifiers) }
				.flatMap { field -> rawClasses(field.genericType).map { "${cls.simpleName}.${field.name}" to it } }
		val parameters =
			cls.declaredConstructors.flatMap { constructor ->
				constructor.genericParameterTypes.flatMap { type ->
					rawClasses(type).map { "${cls.simpleName}()" to it }
				}
			}
		return fields + parameters
	}

	/** Every type [RoutingThread] holds, following the classes of its own package. */
	private fun reachableTypes(): List<Pair<String, Class<*>>> {
		val seen = mutableSetOf<Class<*>>()
		val result = mutableListOf<Pair<String, Class<*>>>()
		val pending = ArrayDeque(listOf<Class<*>>(RoutingThread::class.java))
		while (pending.isNotEmpty()) {
			val cls = pending.removeFirst()
			if (!seen.add(cls)) continue
			val held = heldTypes(cls)
			result += held
			held
				.map { it.second }
				.filter { it.`package`?.name == RoutingThread::class.java.`package`.name }
				.forEach(pending::addLast)
		}
		return result
	}

	@Test
	fun `(d) the routing thread holds no reservation navigator route-finder context or actuator type`() {
		val violations =
			reachableTypes()
				.filter { (_, type) -> forbidden.any { it.isAssignableFrom(type) } }
				.map { (where, type) -> "$where: ${type.name}" }

		assertThat(violations).isEmpty()
	}

	@Test
	fun `(d) the check is not vacuous`() {
		val reached = reachableTypes().map { it.second }
		assertThat(reached).contains(RoutingHandOff::class.java)
		assertThat(reached).contains(RoutedCommandLedger::class.java)
		assertThat(reached).contains(PlanningSnapshotSource::class.java)
		assertThat(forbidden.any { it.isAssignableFrom(NetworkActuatorPort::class.java) }).isTrue()
		assertThat(forbidden.any { it.isAssignableFrom(RoutingHandOff::class.java) }).isFalse()
	}
}
