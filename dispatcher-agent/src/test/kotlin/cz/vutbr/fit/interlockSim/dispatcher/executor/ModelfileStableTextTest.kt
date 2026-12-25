/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.executor

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import org.junit.jupiter.api.Test

/**
 * The form of a Modelfile that is hashed (Issue #1835): `/api/show` lists the `PARAMETER` lines in no fixed order,
 * so only their order between keys must not change the hash.
 */
class ModelfileStableTextTest {
	private fun stable(text: String) = OllamaModelfileHashSource.stableModelfileText(text)

	private fun modelfile(vararg parameters: String) =
		(
			listOf(
				"FROM /blobs/sha256-aa",
				"TEMPLATE {{ .Prompt }}"
			) + parameters + "LICENSE \"\"\"Text\nPARAMETER zz 1\n\"\"\""
		).joinToString("\n", postfix = "\n")

	@Test
	fun `another order of the PARAMETER lines gives the same text`() {
		val one = modelfile("PARAMETER top_p 0.95", "PARAMETER num_predict 8192", "PARAMETER temperature 1")
		val other = modelfile("PARAMETER temperature 1", "PARAMETER top_p 0.95", "PARAMETER num_predict 8192")

		assertThat(stable(other)).isEqualTo(stable(one))
		assertThat(stable(one))
			.isEqualTo(modelfile("PARAMETER num_predict 8192", "PARAMETER temperature 1", "PARAMETER top_p 0.95"))
	}

	@Test
	fun `a changed value and another order inside one key give another text`() {
		val base = modelfile("PARAMETER stop <a>", "PARAMETER stop <b>", "PARAMETER top_k 20")

		assertThat(
			stable(modelfile("PARAMETER stop <a>", "PARAMETER stop <b>", "PARAMETER top_k 21"))
		).isNotEqualTo(stable(base))
		assertThat(
			stable(modelfile("PARAMETER stop <b>", "PARAMETER stop <a>", "PARAMETER top_k 20"))
		).isNotEqualTo(stable(base))
		assertThat(
			stable(modelfile("PARAMETER top_k 20", "PARAMETER stop <a>", "PARAMETER stop <b>"))
		).isEqualTo(stable(base))
	}

	@Test
	fun `a PARAMETER line inside a block is not moved`() {
		val text = "SYSTEM \"\"\"\nPARAMETER z 1\nPARAMETER a 2\n\"\"\"\nPARAMETER b 3\nPARAMETER a 4\n"

		assertThat(stable(text))
			.isEqualTo("SYSTEM \"\"\"\nPARAMETER z 1\nPARAMETER a 2\n\"\"\"\nPARAMETER a 4\nPARAMETER b 3\n")
	}

	@Test
	fun `a quote inside a line does not close a block`() {
		val block = "SYSTEM \"\"\"Write \"\"\"hello\nsay \"\"\" first\nPARAMETER z 1\nPARAMETER a 2\n\"\"\"\n"

		assertThat(stable(block + "PARAMETER b 3\nPARAMETER a 4\n"))
			.isEqualTo(block + "PARAMETER a 4\nPARAMETER b 3\n")
	}

	@Test
	fun `a quoted value over several lines moves as one statement`() {
		val text = "PARAMETER stop \"one\ntwo\"\nPARAMETER num_ctx 1\n"

		assertThat(stable(text)).isEqualTo("PARAMETER num_ctx 1\nPARAMETER stop \"one\ntwo\"\n")
	}

	@Test
	fun `a last line without a line end stays without one`() {
		assertThat(stable("PARAMETER b 1\nPARAMETER a 2")).isEqualTo("PARAMETER a 2\nPARAMETER b 1")
	}

	@Test
	fun `an unclosed block leaves the raw text`() {
		val text = "PARAMETER b 1\nPARAMETER a 2\nSYSTEM \"\"\"\nno end\n"

		assertThat(stable(text)).isEqualTo(text)
	}
}
