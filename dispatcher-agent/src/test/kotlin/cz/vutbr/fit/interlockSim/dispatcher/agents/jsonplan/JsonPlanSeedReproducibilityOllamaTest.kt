/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.SeededOllamaJsonClient
import cz.vutbr.fit.interlockSim.dispatcher.testutil.OllamaTestSeeds
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The one manual reproducibility measurement of the JSON-plan mode (Issue #1632, criterion "3 recorded
 * `cervenyUjezdAI` messages × 5 calls with one seed give byte-equal answers per message, and a second seed gives a
 * different answer on at least one message"), on `qwen2.5:7b-instruct` at its profile temperature (not 0).
 *
 * Manual only: it runs only when the environment variable `INTERLOCKSIM_JSONPLAN_MESSAGES=<dir>` (the Gradle test JVM
 * inherits the environment, not `-D` flags) names a directory with the recorded
 * `system.txt` and the cycle messages `message-*.txt` (at least three; the first three are used), and it needs a live
 * Ollama. Without it the test is skipped, so `integrationTest` never calls a model through it. Record the result
 * in the PR with the Ollama version, the commit and the jar sha256; a call that fails for infrastructure is rerun, a
 * model answer never.
 */
@Tag("ollama-test")
class JsonPlanSeedReproducibilityOllamaTest {
	@Test
	fun `the same message and seed give a byte-equal answer, another seed a different one`() {
		val dir = System.getenv(MESSAGES_VARIABLE)?.let(::File)
		assumeTrue(dir != null && dir.isDirectory, "set $MESSAGES_VARIABLE=<dir> to run this manual measurement")
		val system = File(checkNotNull(dir), "system.txt").readText()
		val messages = dir.listFiles { file -> file.name.matches(Regex("message-.*\\.txt")) }.orEmpty().sortedBy { it.name }
		check(messages.size >= MESSAGES) { "need $MESSAGES recorded messages in $dir, found ${messages.size}" }
		val profile = checkNotNull(DispatcherModelProfiles.shipped.byTag(MODEL))
		val config = OllamaExecutorConfig.default().forProfile(profile)
		val schema =
			JsonPlanSchema.of(
				ToolGroupRegistry().assembleV2Tools(V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY }), SinkHolder()),
				profile.maxActionsPerTick
			)

		fun answer(
			message: File,
			seed: Long
		): String = runBlocking { SeededOllamaJsonClient.chat(config, system, message.readText(), schema, seed).content }

		val primary =
			messages.take(MESSAGES).associateWith { message ->
				(1..CALLS).map { answer(message, OllamaTestSeeds.PRIMARY) }
			}
		val secondary = messages.take(MESSAGES).associateWith { answer(it, OllamaTestSeeds.SECONDARY) }

		primary.forEach { (message, answers) ->
			println("JSON-plan seed ${OllamaTestSeeds.PRIMARY} ${message.name}: ${answers.distinct().size} distinct of $CALLS")
			assertThat(answers.distinct().size, name = "distinct answers to ${message.name}").isEqualTo(1)
		}
		assertThat(
			primary.any { (message, answers) -> answers.first() != secondary.getValue(message) },
			name = "seed ${OllamaTestSeeds.SECONDARY} answers one message differently"
		).isTrue()
	}

	private companion object {
		const val MESSAGES_VARIABLE = "INTERLOCKSIM_JSONPLAN_MESSAGES"
		const val MODEL = "qwen2.5:7b-instruct"
		const val MESSAGES = 3
		const val CALLS = 5
	}
}
