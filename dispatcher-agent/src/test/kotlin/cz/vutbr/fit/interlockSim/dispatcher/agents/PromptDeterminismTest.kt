/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import assertk.assertThat
import assertk.assertions.isEqualTo
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * P8 prompt-determinism golden-file tests (SP2c.10, Issue #833).
 *
 * ## P8 guarantee
 *
 * **Prompt determinism is delivered:** a recorded snapshot sequence always produces a byte-identical prompt
 * sequence. Issue #1620 removed the F1 paused-clock budget (`PausedClockTickBudget`) with the `DispatchTickLoop`
 * family, and its two wrapper tests with it: no LLM run uses the paused-clock regime any more, and the
 * paused-clock ruling's constraints C1-C4 are held by the tests its historical note names.
 *
 * **Decode determinism is NOT delivered** on the production tool-calling path. SP2c.27 (Issue
 * #850) established that Koog's `OllamaClient` (1.1.1, unchanged in 1.5.0) is `final` with `internal` DTOs and that
 * `LLMParams.additionalProperties` flattens into the request root rather than inside `options` —
 * so no path exists to seed the Ollama sampler from the production tool-calling dispatcher (Issue
 * #894, settled). P8's guarantee covers only the **prompt half**: a recorded snapshot sequence
 * always produces a byte-identical prompt sequence.
 *
 * These tests serve as the "golden file" acceptance criterion:
 * - A fixed, pre-recorded [RenderContext] (from [RendererFixtures.tick41Context]) is rendered
 *   repeatedly by [CompactTextRenderer].
 * - Every run produces byte-identical output — this is the prompt that would be sent to the LLM.
 *
 * @since Issue #833 (SP2c.10 — Goal 10 timing regimes F1+F2)
 */
@DisplayName("SP2c.10/P8 — F1 prompt-determinism golden-file (#833)")
@Timeout(10, unit = TimeUnit.SECONDS)
class PromptDeterminismTest {
	private val renderer = CompactTextRenderer()
	private val ctx = RendererFixtures.tick41Context
	private val ctx0 = RendererFixtures.tick0Context

	// ── Renderer determinism (P8 prompt half) ─────────────────────────────────

	/**
	 * The canonical recorded snapshot (tick 41) always produces the same prompt bytes.
	 * This is the primary golden-file assertion for P8's prompt-determinism half.
	 */
	@RepeatedTest(10)
	@DisplayName("P8/F1: CompactTextRenderer produces identical bytes for the recorded tick-41 snapshot")
	fun tick41SnapshotIsDeterministic() {
		val first = renderer.render(ctx)
		val second = renderer.render(ctx)
		assertThat(second).isEqualTo(first)
	}

	/**
	 * Tick-0 edge case: first tick (no previous observation) is deterministic too.
	 */
	@RepeatedTest(10)
	@DisplayName("P8/F1: CompactTextRenderer is deterministic at tick-0 (no previous observation)")
	fun tick0SnapshotIsDeterministic() {
		val first = renderer.render(ctx0)
		val second = renderer.render(ctx0)
		assertThat(second).isEqualTo(first)
	}
}
