/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.executor

import kotlinx.serialization.Serializable

/**
 * The model profile an LLM run ran on, as Ollama reported it at run start (Issue #1342).
 *
 * Lives in `executor` — the package whose `/api/show` fetch produces it — so the executor's
 * `ModelfileHashSource` depends on no `planner` type (the one executor→planner import the 2026-11-27
 * review round flagged), while the run snapshot in `planner` serializes this record as its
 * [DispatcherRunSnapshot.modelProfile] field, as the established `planner`-imports-`executor`
 * direction already does everywhere else.
 *
 * The dispatcher's output cap cannot be sent through Koog 1.1.1 (`maxTokens` never reaches the
 * wire), so it lives in the Modelfile of a derived local Ollama tag as `PARAMETER num_predict`.
 * This record names that tag and pins exactly which Modelfile ran, so two runs on the same tag name
 * but a rebuilt Modelfile are never pooled as one configuration.
 *
 * @property tag The Ollama model tag the run used (`OllamaExecutorConfig.modelName`).
 * @property modelfileSha256 SHA-256 of the stable form of the `modelfile` string `/api/show` returned for [tag]
 *   ([OllamaModelfileHashSource.stableModelfileText]; a file written before Issue #1835 hashes the raw string), as
 *   UTF-8 bytes, lowercase hex; `null` when the call failed — *not measured*, never "no Modelfile".
 * @property numPredict The `num_predict` value of the tag's parameters; `null` when the call failed,
 *   the Modelfile sets none, or the configured value is non-positive (Ollama's `-1` means no cap —
 *   then Ollama's own default applies and no cap is configured).
 *
 * The declared model profile (Issue #1587, schema 26) adds the values that `RunParameters` does not already record,
 * so every profile value is in the run JSON exactly once. Each is `null` in a file written before schema 26:
 *
 * @property profileId The id of the declared profile the run was wired with.
 * @property think The `think` flag the requests carried; `null` = no `think` key (or a file before schema 26).
 * @property numCtx The fixed context window (`num_ctx`) of the requests.
 * @property toolMode The name of the profile's tool mode.
 * @property maxAgentIterations Koog's node-iteration cap of one cycle.
 * @property expectedP95CycleLatencySeconds The p95 cycle latency the profile expects, wall seconds.
 * @property idleBoundSimSeconds The idle bound the profile gave the idle-work trigger, simulated seconds.
 * @property warningLeadTimeSimSeconds The warning lead time of #1249, simulated seconds.
 * @property profileMatch Whether the measured part equals the declared one; `null` when the read did not measure;
 *   `false` whenever [profileOverrides] is not empty (Issue #1636: an overridden profile is not the declared one).
 * @property profileOverrides The profile keys a `-D` flag changed for this run, sorted.
 * @property minimumPacedSpeed The lowest rate the R10 pacing controller may pace the run at (Issue #1618, schema 49);
 *   `null` in a file before schema 49.
 */
@Serializable
data class ModelProfileRecord(
	val tag: String,
	val modelfileSha256: String?,
	val numPredict: Int?,
	val profileId: String? = null,
	val think: Boolean? = null,
	val numCtx: Long? = null,
	val toolMode: String? = null,
	val maxAgentIterations: Int? = null,
	val expectedP95CycleLatencySeconds: Double? = null,
	val idleBoundSimSeconds: Double? = null,
	val warningLeadTimeSimSeconds: Double? = null,
	val profileMatch: Boolean? = null,
	val profileOverrides: List<String>? = null,
	val minimumPacedSpeed: Double? = null
)
