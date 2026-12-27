/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480, ADR part 1 named test): the translator reads only the snapshot, the route table and the commands.
 */
package cz.vutbr.fit.interlockSim.command.translate

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotIn
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.testutil.SourceScan
import org.junit.jupiter.api.Test
import java.io.File
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type

/**
 * `TranslatorIsolationArchitectureTest` of command-model ADR part 1 ("Named tests"): no
 * `PathReservationService`, `TopologyNavigator` or `RouteFinder` reference from the translator, and none
 * of the way round through `SimulationContext` or `NetworkActuatorPort` either. Four parts:
 *
 * - **(a) allowlist**: the constructor-parameter and field types of every class of the translator package
 *   are only the planning snapshot, the route table, the command types, the #1463 denial types, the
 *   translator's own value types and Kotlin and stdlib value types;
 * - **(b) source scan** of the translator package directory for the six forbidden simple names;
 * - **(c) package rule**: the translator package is not `context` or `context.navigation`;
 * - **(d)** the routing-thread class of #1481 holds none of those types. It lives in `:dispatcher-agent`, so
 *   part (d) is `RoutingThreadIsolationArchitectureTest` there: a reflection check of `RoutingThread` and the
 *   classes of its package that it holds.
 *
 * Part **(e)** (#1579) keeps the dependency one way: the translator reads `ports`, but no `ports` source imports
 * the translator package or names it inline (a fully-qualified reference in code). The far-side rule helpers
 * that the train-lifecycle port shares with the translator (`clearOfAhead`, `forTrainWillPass`) therefore
 * live in `ports`.
 */
class TranslatorIsolationArchitectureTest {
	private companion object {
		const val TRANSLATOR_PACKAGE = "cz.vutbr.fit.interlockSim.command.translate"

		/** An import of, or a fully-qualified inline reference to, the translator package (Issue #1579 review). */
		fun namesTheTranslatorPackage(codeLine: String): Boolean =
			codeLine.trimStart().startsWith("import $TRANSLATOR_PACKAGE.") || codeLine.contains("$TRANSLATOR_PACKAGE.")

		val ROOT_SPELLINGS =
			listOf(
				"src/commonMain/kotlin/cz/vutbr/fit/interlockSim/command/translate",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/command/translate"
			)

		val PORTS_ROOT_SPELLINGS =
			listOf(
				"src/commonMain/kotlin/cz/vutbr/fit/interlockSim/ports",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/ports"
			)

		/** The sources of the static train plan (Issue #1644), under the ports root. */
		val TRAIN_PLAN_SOURCES = listOf("TrainPlan.kt", "TrainPlanHolder.kt")

		val FORBIDDEN_NAMES =
			listOf(
				"PathReservationService",
				"TopologyNavigator",
				"RouteFinder",
				"SimulationContext",
				"NetworkActuatorPort",
				"DispatchLoopActuatorPort"
			)

		/** Packages whose every type is a value the translator may hold. */
		val ALLOWED_PACKAGES =
			setOf(
				TRANSLATOR_PACKAGE,
				"cz.vutbr.fit.interlockSim.command",
				"cz.vutbr.fit.interlockSim.ports.denial"
			)

		/** Single value types outside those packages. */
		val ALLOWED_TYPES =
			setOf(
				"cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot",
				"cz.vutbr.fit.interlockSim.ports.RouteTable",
				"cz.vutbr.fit.interlockSim.ports.RoutePrecondition",
				"cz.vutbr.fit.interlockSim.ports.SwitchSetting"
			)

		val STDLIB_VALUE_TYPES =
			setOf(
				"java.lang.String",
				"java.lang.Long",
				"java.lang.Integer",
				"java.lang.Boolean",
				"java.lang.Double",
				"java.lang.Object",
				"java.util.List",
				"java.util.Set",
				"java.util.Map",
				"java.util.Collection",
				"kotlin.jvm.internal.DefaultConstructorMarker"
			)

		fun allowed(type: Type): Boolean =
			when (type) {
				is Class<*> -> {
					type.isPrimitive ||
						type.name in STDLIB_VALUE_TYPES ||
						type.name in ALLOWED_TYPES ||
						type.`package`?.name in ALLOWED_PACKAGES
				}

				is ParameterizedType -> {
					allowed(type.rawType) && type.actualTypeArguments.all { allowed(it) }
				}

				else -> {
					true
				}
			}
	}

	/** Every compiled class of the translator package, read from the directory its classes were loaded from. */
	private val translatorClasses: List<Class<*>> by lazy {
		val location =
			File(
				CommandTranslator::class.java.protectionDomain.codeSource.location
					.toURI()
			)
		val dir = File(location, TRANSLATOR_PACKAGE.replace('.', '/'))
		dir
			.listFiles { file -> file.extension == "class" }
			.orEmpty()
			.sortedBy { it.name }
			.map { Class.forName("$TRANSLATOR_PACKAGE.${it.nameWithoutExtension}") }
	}

	private val translatorSources: List<File> by lazy {
		SourceScan.kotlinFiles(SourceScan.directory(*ROOT_SPELLINGS.toTypedArray()))
	}

	@Test
	fun `(a) every field and constructor parameter of the translator classes is an allowed value type`() {
		val violations =
			translatorClasses.flatMap { cls ->
				val fields =
					cls.declaredFields
						.filterNot { Modifier.isStatic(it.modifiers) && it.type == cls }
						.filterNot { it.isSynthetic }
						.filterNot { allowed(it.genericType) }
						.map { "${cls.simpleName}.${it.name}: ${it.genericType.typeName}" }
				val parameters =
					cls.declaredConstructors.filterNot { it.isSynthetic }.flatMap { constructor ->
						constructor.genericParameterTypes
							.filterNot { allowed(it) }
							.map { "${cls.simpleName}(${it.typeName})" }
					}
				fields + parameters
			}

		assertThat(violations).isEmpty()
	}

	@Test
	fun `(a) the allowlist is not vacuous`() {
		assertThat(translatorClasses.size).isGreaterThan(5)
		assertThat(translatorClasses.any { it.simpleName == "PlanningView" }).isTrue()
		assertThat(allowed(Class.forName("cz.vutbr.fit.interlockSim.context.SimulationContext"))).isFalse()
		assertThat(allowed(Class.forName("cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort"))).isFalse()
	}

	@Test
	fun `(b) no translator source names a reservation navigator route-finder context or actuator type`() {
		val hits =
			translatorSources.flatMap { file ->
				val lines = file.readLines()
				SourceScan
					.codeLines(lines)
					.withIndex()
					.filter { (_, code) -> FORBIDDEN_NAMES.any { Regex("\\b$it\\b").containsMatchIn(code) } }
					.map { "${file.name}:${it.index + 1}: ${lines[it.index].trim()}" }
			}

		assertThat(hits).isEmpty()
	}

	@Test
	fun `(b) the source scan is not vacuous`() {
		assertThat(translatorSources.size).isGreaterThan(3)
		assertThat(translatorSources.any { it.name == "CommandTranslator.kt" }).isTrue()
	}

	@Test
	fun `(c) the translator package is not context or context navigation`() {
		assertThat(TRANSLATOR_PACKAGE).isNotIn(
			"cz.vutbr.fit.interlockSim.context",
			"cz.vutbr.fit.interlockSim.context.navigation"
		)
		assertThat(
			CommandTranslator::class.java.`package`.name
				.startsWith("cz.vutbr.fit.interlockSim.context")
		).isFalse()
	}

	/**
	 * Part (f), Issue #1644: the static train plan the routing side reads imports nothing from the forbidden list of
	 * #1467 §8. Its sources import only the Kotlin standard library and name none of the six forbidden types.
	 */
	@Test
	fun `(f) the train plan imports nothing but the Kotlin standard library and names no forbidden type`() {
		val portsDir = SourceScan.directory(*PORTS_ROOT_SPELLINGS.toTypedArray())
		val planSources = TRAIN_PLAN_SOURCES.map { portsDir.resolve(it) }
		val hits =
			planSources.flatMap { file ->
				val lines = file.readLines()
				SourceScan
					.codeLines(lines)
					.withIndex()
					.filter { (_, code) ->
						val trimmed = code.trimStart()
						(trimmed.startsWith("import ") && !trimmed.startsWith("import kotlin.")) ||
							FORBIDDEN_NAMES.any { Regex("\\b$it\\b").containsMatchIn(code) }
					}.map { "${file.name}:${it.index + 1}: ${lines[it.index].trim()}" }
			}

		assertThat(planSources.all { it.isFile }, name = "train plan sources found").isTrue()
		assertThat(hits).isEmpty()
	}

	@Test
	fun `(e) no ports source imports the translator package`() {
		val portsSources = SourceScan.kotlinFiles(SourceScan.directory(*PORTS_ROOT_SPELLINGS.toTypedArray()))
		val hits =
			portsSources.flatMap { file ->
				val lines = file.readLines()
				SourceScan
					.codeLines(lines)
					.withIndex()
					.filter { (_, code) -> namesTheTranslatorPackage(code) }
					.map { "${file.name}:${it.index + 1}: ${lines[it.index].trim()}" }
			}

		assertThat(portsSources.size, name = "ports sources scanned").isGreaterThan(0)
		assertThat(portsSources.any { it.name == "ForTrainWay.kt" }).isTrue()
		assertThat(portsSources.any { it.name == "DefaultTrainLifecyclePort.kt" }).isTrue()
		assertThat(hits).isEmpty()
	}
}
