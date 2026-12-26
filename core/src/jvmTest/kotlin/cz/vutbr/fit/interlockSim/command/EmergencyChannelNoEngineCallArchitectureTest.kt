/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import cz.vutbr.fit.interlockSim.testutil.SourceScan
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier

/**
 * `EmergencyChannelNoEngineCallArchitectureTest` (the #1450 ruling, KTL finding 3): the emergency queue file reaches
 * no kDisco engine, and the queue's only public entry point for writers is `post`, which takes only the value-type
 * `Restricting` commands. Out of scope: the drain's call into the route releaser, which reaches the engine
 * legitimately on the simulation thread.
 */
class EmergencyChannelNoEngineCallArchitectureTest {
	private val queueFile =
		SourceScan
			.directory(
				"src/commonMain/kotlin/cz/vutbr/fit/interlockSim/command",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/command"
			).resolve("EmergencyCommandQueue.kt")

	@Test
	fun `the queue file imports nothing from kDisco`() {
		val imports = queueFile.readLines().filter { it.startsWith("import ") }

		assertThat(imports.filter { it.contains("cz.ksimulantenbande.kdisco") }).isEmpty()
	}

	@Test
	fun `post is the only public writer and takes only a Restricting command`() {
		val writers =
			EmergencyCommandQueue::class.java.declaredMethods
				.filter { Modifier.isPublic(it.modifiers) && it.name.startsWith("post") && !it.isSynthetic }
		val parameterTypes = writers.map { it.name to it.parameterTypes.first() }.distinct()

		assertThat(parameterTypes).containsExactly("post" to LowLevelCommand.Restricting::class.java)
	}
}
