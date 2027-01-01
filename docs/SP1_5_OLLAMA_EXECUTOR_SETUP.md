# SP1.5 Ollama Executor Configuration Guide

**Issue:** #550  
**Phase:** SP1.5 (Configure local Ollama executor)  
**Goal:** Goal 10 — AI-driven railway dispatcher  
**Last Updated:** 2026-07-17 (real GPU device-passthrough config, 8GB VRAM)

**Verified 2026-07-17:** The Docker Compose GPU device block (`deploy.resources.reservations.devices`,
`driver: nvidia`) was validated with `docker compose config` (renders as well-formed Compose
device reservation). The CPU-only path was proven end-to-end against a live container: `docker
compose up -d ollama` → auto-pulled `qwen2.5:7b-instruct` (confirmed `"tools"` in its capability
list) → both `@Tag("ollama-test")` proof-of-connection tests passed via
`./gradlew :dispatcher-agent:integrationTest`, including `OllamaSimpleExecutor.getExecutor()`
connecting to the containerized instance. Live NVIDIA GPU passthrough was not exercised (host
lacks `nvidia-container-toolkit`); only the config's structural correctness is verified.

## Overview

SP1.5 configures a local Ollama LLM executor for the railway dispatcher agent. This provides:
- **No external API calls** — runs locally on your machine
- **No network dependency** — works offline after initial model pull
- **Reproducible runs** — same model, temperature, and timeout settings
- **Koin-bound DI** — seamless integration with the agent framework

## Architecture

### Components

| Component | Purpose | Scope |
|-----------|---------|-------|
| `OllamaExecutorConfig` (SP1.3) | Configuration and connectivity validation | Singleton |
| `OllamaConnectivityChecker` (SP1.3) | Proof-of-connection testing | Stateless |
| `OllamaSimpleExecutor` (SP1.5) | Executor initialization and lifecycle | Singleton |
| Koog `PromptExecutor` | Koog's LLM inference interface (returned by above) | Singleton |

### Data Flow

```
OllamaSimpleExecutor (Koin singleton)
    ↓
Builds an OllamaClient at the configured endpoint (lazy, on first access)
    ↓
Wraps it in a MultiLLMPromptExecutor(LLMProvider.Ollama to client) — a PromptExecutor
    ↓
Returns to agents for LLM calls (SP1.6+)
```

(This is what Koog's `simpleOllamaAIExecutor()` convenience function does internally; we
construct it directly since that function's module, `ai.koog:prompt-executor-llms-all`, isn't
published as a standalone artifact at the pinned Koog version (version comes from `koogVersion` in `gradle.properties`) — see `OllamaSimpleExecutor`'s
class doc.)

## Setup Instructions

### 1. Option A: Native Ollama (Fastest, GPU-enabled)

**For Linux/macOS/Windows:**

1. Download and install Ollama from https://ollama.ai/
2. Start the Ollama server:
   ```bash
   ollama serve
   ```
   (Runs on `http://localhost:11434` by default)

3. Pull the recommended model in a separate terminal:
   ```bash
   ollama pull qwen2.5:7b-instruct
   ```
   (First pull: ~4.7GB, takes a few minutes; subsequent runs use cached model)

4. Run the interlocking simulator tests:
   ```bash
   ./gradlew :dispatcher-agent:integrationTest
   ```

### 2. Option B: Docker Compose (Cross-platform, GPU support)

**Prerequisites:**
- Docker and Docker Compose installed
- For GPU: `nvidia-container-toolkit` installed and the Docker runtime configured (NVIDIA). Ollama auto-detects the GPU — there are **no** `OLLAMA_CUDA` / `OLLAMA_ROCM` environment variables; those are not real Ollama knobs.

**CPU-only (works everywhere, slower):**
```bash
docker compose --profile ollama up -d --wait ollama
./gradlew :dispatcher-agent:integrationTest
```

**GPU with CUDA (fast, requires NVIDIA GPU + nvidia-container-toolkit):**
```bash
# 1. One-time host setup (gives Docker access to the NVIDIA GPU):
sudo dnf install nvidia-container-toolkit
sudo nvidia-ctk runtime configure --runtime=docker
sudo systemctl restart docker

# 2. Uncomment the deploy.resources.reservations.devices block (driver: nvidia)
#    in the `ollama` service of docker-compose.yml. Ollama auto-detects CUDA -- no env
#    var needed. Optionally cap VRAM to 8GB:
export OLLAMA_MAX_VRAM=8589934592  # 8GB limit (in bytes; 8589934592 = 8 GiB)

# 3. Build and start Ollama with GPU support
docker compose --profile ollama up -d --wait ollama

# 4. Verify the GPU is actually in use (Processor column should say GPU, not CPU):
docker compose exec -T ollama ollama ps

# 5. Run tests
./gradlew :dispatcher-agent:integrationTest
```

To **force** a specific backend (optional, e.g. when auto-detection picks the wrong one),
set `OLLAMA_LLM_LIBRARY=cuda_v11` (NVIDIA) in the `ollama` service environment.

**GPU with ROCm (for AMD GPUs):**
```bash
# Switch the image in docker-compose.yml to ollama/ollama:rocm, and use the AMD device
# reservation (driver: amd) in the deploy.resources.reservations.devices block. Optionally
# force the backend:
export OLLAMA_LLM_LIBRARY=rocm_v6
export OLLAMA_MAX_VRAM=8589934592

docker compose --profile ollama up -d --wait ollama
./gradlew :dispatcher-agent:integrationTest
```

### 3. Verify Setup

Check that Ollama is reachable:
```bash
curl http://localhost:11434/api/tags
```

Expected output: JSON list of pulled models, including `qwen2.5:7b-instruct`.

## Configuration

### OllamaExecutorConfig Defaults

| Setting | Default | Purpose |
|---------|---------|---------|
| `ollamaEndpoint` | `http://localhost:11434` | Where Ollama is running |
| `modelName` | `qwen2.5:7b-instruct` | Model for LLM decisions |
| `temperature` | `0.7` | Sampling randomness (0.0 = deterministic, 1.0 = max random) |
| `topP` | `0.9` | Nucleus sampling cutoff |
| `maxTokens` | `1024` | **No effect** — never reaches Ollama (see "Output-token cap" below) |
| `inferenceTimeout` | `30 seconds` | Max wall-clock time per LLM call |
| `retryAttempts` | `3` | Retries on transient failure |

**Note:** only `ollamaEndpoint` is consumed at executor-construction time (as the
`OllamaClient`'s `baseUrl`). `modelName` is not judged by name since Issue #1633: whether the model
calls tools is read from its `/api/show` capabilities by the LLM run preflight (`LlmRunPreflight`,
Issue #1626); `temperature`/`topP`/`maxTokens`/`inferenceTimeout` are per-call
`Prompt`/`LLModel` parameters in Koog's API and are threaded through when a `Prompt` is
built and executed — that wiring is SP1.6 (#551), not this executor.

### Output-token cap: a derived tag with `PARAMETER num_predict` (Issue #1342)

`maxTokens` (and `topP`) have no effect: the pinned Koog version's Ollama client sends only
`temperature` and `num_ctx` in `options`, and `additionalProperties` lands at the request root,
where Ollama does not read options (`OllamaExecutorConfig.noOpSettingWarnings` warns about this at
startup; evidence in `docs/GOAL_10_SP2C27_OLLAMA_CAPABILITY_AUDIT.md`). Lowering `maxTokens` does
not shorten replies and does not stop a runaway generation.

The cap lives in the model profile instead: build a **derived local tag** whose Modelfile sets
`num_predict`, and point the dispatcher at that tag.

```bash
# The number comes from the #992 census of completed generation lengths for the model you use;
# for a thinking model the cap cuts thinking and content together. Do not copy a number from
# another model.
cat > Modelfile.capped <<'MODELFILE'
FROM qwen2.5:7b-instruct
PARAMETER num_predict <cap from the #992 census>
MODELFILE
ollama create qwen2.5:7b-capped -f Modelfile.capped
ollama show qwen2.5:7b-capped --parameters   # must list num_predict

# Run on the derived tag: the model name comes from the 3-tier dispatcher config.
java -ea -Dinterlocksim.dispatcher.model=qwen2.5:7b-capped -jar interlockSim.jar example shuntingLoopAI 333
```

What the dispatcher does with the cap:

- **Run record.** At run start the LLM run calls `POST /api/show` for its tag
  (`OllamaModelfileHashSource`) and records `modelProfile` in the run JSON (schema 15): the tag, the
  SHA-256 of the stable form of the returned `modelfile` and the `num_predict` value from its
  parameters. `/api/show` lists the `PARAMETER` lines in no fixed order, so the hash reads them sorted
  by key (`stableModelfileText`, Issue #1835). A run JSON written before #1835 hashes the raw text, so
  do not compare its hash with a newer one. Two runs on the same tag name but a rebuilt Modelfile
  therefore never look like one configuration. A failed
  call records both figures `null` (not measured) and logs one warning; the preflight then refuses the run.
  A non-positive `num_predict` (`-1` is Ollama's "no cap") records `null` too: no cap is configured.
- **A cut generation acts on nothing.** Koog drops Ollama's `done_reason`, so `OllamaReplyObserver`
  (a Ktor plugin on the dispatcher's own base HTTP client) reads it from every `/api/chat` reply. A
  cycle with a `done_reason == "length"` reply is never retried and never handed to the rule-based
  fallback; the cap stopped that generation before the model finished reasoning, so its own tool
  calls are refused at the actuator emission and reach nothing. With no emission (a call from the
  cut reply is not one) the tick is a `TIMEOUT_NOOP` with cause `THINKING_TRUNCATED`, counted in
  `timeoutNoOpByCause`; a command from an earlier *complete* reply of the same cycle still stands
  and classifies the tick as any action tick. Either way every cut cycle is counted in
  `generationCutCycles` (schema 16, the owner ruling of the 2026-11-27 review round). The circuit
  breaker counts every cut as a failure, so three cuts in a row open the breaker.

### Customize via Code (SP1.6+)

```kotlin
val config = OllamaExecutorConfig(
    ollamaEndpoint = "http://my-ollama:11434",
    modelName = "mistral:7b-instruct-v0.3",
    temperature = 0.5f,
    inferenceTimeout = Duration.ofSeconds(60)
)
val executor = OllamaSimpleExecutor(config)
```

### Customize via Environment

Set `OLLAMA_BASE_URL` to override `ollamaEndpoint` without touching code — `OllamaExecutorConfig.default()`
(used by `DispatcherAgentModule.kt`'s Koin binding) reads it, falling back to `http://localhost:11434`
when unset or blank:

```bash
export OLLAMA_BASE_URL=http://my-ollama:11434
./gradlew :dispatcher-agent:integrationTest
```

**Compose wiring (Stage B, Issue #924, done):** `docker-compose.yml` passes `OLLAMA_BASE_URL`
(default `http://localhost:11434`) to the `app` service, which keeps `network_mode: host`, and
`app` depends optionally on the `ollama` service (profile `ollama`), whose healthcheck is false
until the model is pulled. The dependency only takes effect when `--profile ollama` is on the same
command as `app`; a separate `docker compose run app …` does not wait, so start Ollama with
`up -d --wait` (blocks on the healthcheck) first. Sequence:

```bash
docker compose --profile ollama up -d --wait ollama
docker compose run app java -ea -jar interlockSim.jar example shuntingLoopAI 333
```

**Windows/macOS Docker Desktop note (Issue #770):** `localhost` inside the container won't reach a
native Ollama install or the `ollama` Compose service — not even under `app`'s
`network_mode: host`. Verified 2026-07-19 on Windows 11 + Docker Desktop 29.5.3 (WSL2 backend):
`host.docker.internal` *is* reachable from a `network_mode: host` container, so set
`OLLAMA_BASE_URL=http://host.docker.internal:11434` (in `.env` or the shell) in that scenario.
No change to `app`'s network mode is needed.

## Model Selection

Per **GOAL_10_SP3_1_LLM_MODEL_EVALUATION.md**, tool-capable models (support function calling):

| Model | Size | Speed | Quality | Notes |
|-------|------|-------|---------|-------|
| **qwen2.5:7b-instruct** | 7B | Fast | Excellent | **Recommended** (multilingual, strong tools) |
| llama3.1:8b | 8B | Fast | Very Good | Mature function calling |
| gemma3:4b | 4B | Very Fast | Good | Fallback for ≤4GB VRAM |
| mistral:7b-instruct-v0.3 | 7B | Fast | Very Good | Alternative, weaker tools than qwen |

**Do NOT use:** `mistral`, `llama2` (bare tags without version — lack tool support)

To use a different model:
```bash
ollama pull llama3.1:8b

# Then modify DispatcherAgentModule.kt or pass custom config
```

## VRAM Limits

**Per @bedaHovorka:** Maximum 8GB VRAM for GPU-based inference.

### Docker VRAM Configuration

**Set limit in `.env` file or export before `docker compose up`:**
```bash
# 8GB limit (recommended)
export OLLAMA_MAX_VRAM=8589934592

# 4GB limit (for low-end GPUs)
export OLLAMA_MAX_VRAM=4294967296

# No limit (use all available — not recommended)
export OLLAMA_MAX_VRAM=0
```

**Alternative:** Edit `docker-compose.yml` `ollama` service `environment:` section:
```yaml
environment:
  OLLAMA_MAX_VRAM: 8589934592  # 8GB
```

## Testing

### Unit Tests (Network-Free)

```bash
./gradlew :dispatcher-agent:test
```

Tests: Configuration validation, lazy initialization, resource cleanup.

### Integration Tests with Real Ollama

```bash
# Requires Ollama running at localhost:11434
./gradlew :dispatcher-agent:integrationTest
```

Tests include `@Tag("ollama-test")` proof-of-connection checks:
- **Locally:** Fails if Ollama unreachable (start it first)
- **CI:** Warns and skips if Ollama unavailable (expected in CI)

### Proof-of-Connection Test

```bash
./gradlew :dispatcher-agent:test -i 2>&1 | grep -A5 "local Ollama has"
```

Expected output: Test `local Ollama has the configured tool-capable model pulled` passes.

## Troubleshooting

### "Ollama not reachable at localhost:11434"

**Cause:** Ollama server not running

**Fix:**
- Native: Run `ollama serve` in a terminal
- Docker: Run `docker compose --profile ollama up -d --wait ollama` (`--wait` blocks until the healthcheck passes)

### "Ollama at <endpoint> (OLLAMA_BASE_URL) did not answer in time"

**Cause:** The run-start `/api/show` read ran past its bound. The machine can be overloaded, or the address in
`OLLAMA_BASE_URL` can be wrong. The message does not say that Ollama is down.

**Fix:**
- Check that Ollama runs at this address: `curl <endpoint>/api/tags`
- Check `OLLAMA_BASE_URL`, and reduce the load on the machine
- Start the run again

### "Model 'qwen2.5:7b-instruct' not pulled"

**Cause:** Model not yet downloaded

**Fix:**
- Native: Run `ollama pull qwen2.5:7b-instruct`
- Docker: Will auto-pull on first startup (patience — ~4.7GB download)

### "Model lacks tool support"

**Cause:** Using a model without function-calling support (e.g., `mistral` or `llama2` bare tags)

**Fix:** Pull a tool-capable model:
```bash
ollama pull qwen2.5:7b-instruct
```

### Connection timeout in Docker

**Cause:** Ollama container too slow to start, or model still pulling

**Fix:** `--wait` blocks until the model is pulled and the API answers, so no `sleep` is needed.
Run it only while Ollama is not already running. If the compose `ollama` is already up, the port
check exits 1 by design: check it with `docker compose ps ollama` instead.
```bash
docker compose --profile ollama up -d --wait ollama
./gradlew :dispatcher-agent:integrationTest
```

### Out of Memory (OOM) during model load

**Cause:** GPU VRAM too small, or multiple models loading simultaneously

**Fix:**
- Reduce `OLLAMA_MAX_VRAM` (or set `OLLAMA_NUM_PARALLEL=1` to serialize)
- Use smaller model: `gemma3:4b` instead of `qwen2.5:7b-instruct`

## Koin DI Integration

### Accessing the Executor (SP1.6+)

In your Koog agent code:
```kotlin
// Via Koin DI
val executor: OllamaSimpleExecutor by inject()
val koogExecutor = executor.getExecutor()

// Or constructor injection
class MyAgent(private val executor: OllamaSimpleExecutor) {
    suspend fun decide(): DispatchDecision {
        val koogExecutor = executor.getExecutor()
        // Use koogExecutor for LLM calls
    }
}
```

### Shutdown Cleanup (SP1.6+)

When the application shuts down:
```kotlin
val executor: OllamaSimpleExecutor = get()
executor.close()  // Closes Ollama client, idempotent
```

**`close()` is terminal:** calling `getExecutor()` after `close()` throws `IllegalStateException`
rather than handing back a closed executor. A closed singleton is not re-opened — only call
`close()` when the application (or the executor's Koin scope) is actually shutting down.

## Performance Tuning

### Inference Time

Typical latencies on qwen2.5:7b-instruct:

| Hardware | Cold (first call) | Warm (cached) |
|----------|-------------------|---------------|
| M1/M2 MacBook (GPU) | 2–3 sec | 0.5–1 sec |
| NVIDIA RTX 4090 | 0.5 sec | 0.1–0.2 sec |
| NVIDIA RTX 3060 (12GB) | 1–2 sec | 0.3–0.5 sec |
| CPU-only (Intel i7) | 15–20 sec | 5–10 sec |

**Optimization tips:**
- Use GPU if available (100x faster than CPU)
- Keep model loaded (don't restart Ollama between runs)
- Cap the reply length with a derived tag's `PARAMETER num_predict` (see "Output-token cap" above);
  `maxTokens` has no effect

### Multi-Simulation Concurrency

Since `OllamaSimpleExecutor` is a singleton, all simulations share one Ollama client:
- **Pro:** Reduced memory footprint (one model, not N copies)
- **Con:** LLM calls serialize (only one inference at a time)

For parallel simulations, consider:
- Multiple Ollama instances on different ports (future enhancement)
- A derived tag with a lower `num_predict` (see "Output-token cap" above; `maxTokens` has no effect)

## References

- **Ollama GitHub:** https://github.com/jmorganca/ollama
- **Ollama API Docs:** https://github.com/jmorganca/ollama/blob/main/docs/api.md
- **Koog Framework:** Internal dependency for Koog agents
- **Model Evaluation:** docs/GOAL_10_SP3_1_LLM_MODEL_EVALUATION.md
- **Measured outcome:** docs/GOAL_10_SP2C14_RELIABILITY_REPORT.md

## Related Issues

- **SP1.3** (#548): Configuration and connectivity checking
- **SP1.4** (#549): Perception/actuator tool implementations
- **SP1.5** (#550): Ollama executor backend (THIS ISSUE)
- **SP1.6** (#551): Full Koog agent wiring and LLM decision logic
