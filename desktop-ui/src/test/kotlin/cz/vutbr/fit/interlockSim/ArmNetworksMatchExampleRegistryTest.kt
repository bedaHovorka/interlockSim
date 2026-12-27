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
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import cz.vutbr.fit.interlockSim.testutil.ArmNetworks
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Guard of [ArmNetworks.XML_PATHS] (SP3.1 #1456 Q1, Issue #1459): the list `EntryProbeSingleTargetTest`
 * (`:core`) walks must equal the networks `ExampleRegistry` registers, so a newly registered network
 * fails here until its InOuts are checked for a single entry target.
 *
 * `ExampleRegistry` names every network by a [BuiltinNetworks] path constant (`withExampleContext`
 * defaults to vyhybna, which it also names by constant). The guard reads those constants from the
 * code lines of the source and resolves them to their values; a network named by a string literal
 * instead would bypass the constant scan, so a `.xml"` literal in code fails the second test.
 */
@DisplayName("ArmNetworks equals the networks ExampleRegistry registers (#1456 Q1, Issue #1459)")
class ArmNetworksMatchExampleRegistryTest {
	private val exampleRegistry = File("src/main/kotlin/cz/vutbr/fit/interlockSim/ExampleRegistry.kt")

	@Test
	@DisplayName("every BuiltinNetworks path ExampleRegistry names is in ArmNetworks, and only those")
	fun armNetworksEqualTheRegisteredNetworks() {
		val registered =
			PATH_CONSTANT
				.findAll(codeLines().joinToString("\n"))
				.map { match -> BuiltinNetworks::class.java.getField(match.groupValues[1]).get(null) as String }
				.toSet()

		assertThat(registered).containsExactlyInAnyOrder(*ArmNetworks.XML_PATHS.toTypedArray())
	}

	@Test
	@DisplayName("ExampleRegistry names no network by an XML string literal")
	fun noNetworkByStringLiteral() {
		assertThat(codeLines().filter { XML_LITERAL.containsMatchIn(it) }).isEmpty()
	}

	/** Source lines with KDoc, block and line comments removed (a name in a comment registers nothing). */
	private fun codeLines(): List<String> {
		var inBlockComment = false
		return exampleRegistry.readLines().mapNotNull { raw ->
			val line = raw.trim()
			when {
				inBlockComment -> {
					if (line.contains("*/")) inBlockComment = false
					null
				}

				line.startsWith("/*") -> {
					inBlockComment = !line.contains("*/")
					null
				}

				else -> {
					raw.substringBefore("//")
				}
			}
		}
	}

	private companion object {
		val PATH_CONSTANT = Regex("""BuiltinNetworks\.(\w+_XML_PATH)\b""")
		val XML_LITERAL = Regex("""\.xml"""")
	}
}
