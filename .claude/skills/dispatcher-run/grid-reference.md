# Grid and run-file reference

For the skill `dispatcher-run`. The code is the authority: `SweepAxes`, `SweepCell`, `SweepGridCheck` (sweep) and
`AcceptanceRunFile` (acceptance test). Both files are strict JSON: an unknown key or a comment does not load.

## The aiSweep grid

The sweep runs every combination of the axes, `repeat` times each. This grid loads (10 runs):

```json
{
  "endTimeSeconds": 600,
  "repeat": 10,
  "perRunTimeoutSeconds": 900,
  "axes": {
    "example": ["shuntingLoopAI"],
    "model": ["qwen2.5:7b-instruct"],
    "temperature": [0.28],
    "tickPeriodMs": [0],
    "historyN": [0],
    "maxActionsPerTick": [3]
  }
}
```

For the rule-based control arm, take out `model` and `temperature` and use the example without `AI`
(`"example": ["shuntingLoop"]`), with the same `endTimeSeconds` and `repeat`. It takes seconds per run. Run it into the same `--out`
folder, so that one report compares both arms. The 900 s fit `qwen2.5` on this example (about 320 s; unchecked: no run record found in the tree as of
2026-12-28), not
ThinkingCap (step 1 of the skill).

| Key | Default | What it does |
|---|---|---|
| `endTimeSeconds` | 600 | Simulated length of a run. Not in the run id. |
| `repeat` | 10 | Runs per cell. `--repeat` replaces it. |
| `perRunTimeoutSeconds` | 900 | Wall time, then the run is killed as `TIMEOUT_ABORT`. `--timeout` replaces it. |
| `campaign` | false | See "Campaign" below. |
| `poolOverSeeds` | false | The report adds one line per group, `pooled over n seed sets`. It repeats the runs of the lines above it and is not the verdict of the arm. |

### The 12 axes

An axis is a list. Every axis refuses an empty list and a value that is listed twice.

| Axis | Who takes it, what is refused | If you leave it out | In the run id |
|---|---|---|---|
| `example` | Every example name. A blank name is refused; **a misspelled one is not**: check the name in the dry run. | `shuntingLoopAI` | `ex-` |
| `model` | LLM examples. An Ollama tag with a shipped profile. Refused together with `profile`. | the default profile | `m-`, else `m-default` |
| `temperature` | LLM examples. A negative value means "not set". | the profile's value | `t-`, else `t-default` |
| `tickPeriodMs` | Every cell. 0 or more: the shortest wall time between two cycles. | 0 | `p-` |
| `historyN` | Every cell. 0 or more: past cycles shown in the prompt. **Always write it.** | **3**, but the shipped value is 0 | `h-` |
| `maxActionsPerTick` | Every cell. 1 or more. | the profile's value; 3 without `profile`. A value in the grid wins. | `a-` |
| `inferenceTimeoutSeconds` | LLM examples. 1 or more: the limit of one whole cycle. | the profile's value | `it-`, else `it-default` |
| `promptVariant` | LLM examples. `BASELINE`, `REVISED`, `REVISED_STRUCTURAL` (V1 tools), `V2` or `V2_REAL_CALLS` (V2 tools, not with `JSON_PLAN`). Another name is refused. | the profile's value | `pv-`, else `pv-default` |
| `profile` | LLM examples; a rule-based cell ignores it. An id of `dispatcher-model-profiles.properties`. An unknown id is refused, and so is a profile that does not load with the values of the cell. | the tag picks the profile | `pr-`, only if set |
| `llmSeed` | Only cells that run in `JSON_PLAN`; another LLM cell is refused, a rule-based cell ignores it. Koog cannot send a seed with tool calls. | 42 in `JSON_PLAN` | `ls-`, only if set |
| `trafficSeed` | The vyhybna, Cerveny Ujezd and Praha examples (`TRAFFIC_SEED_EXAMPLES`). Refused on the `*Sync` examples, `multiTrainLoop` and `threeTrainLoop`. | the example's seed, 0 | `ts-`, only if set |
| `toolMode` | LLM examples only; refused on a rule-based one. `INLINED_TOOL_CALLS`, `NATIVE_TOOL_RESULTS` or `JSON_PLAN` (needs `V2`). | the profile's value | `tm-`, only if set |

- A run id looks like `sweep-ex-shuntingLoopAI_m-qwen2.5-7b-instruct_t-0.28_p-0_h-0_a-3_it-default_pv-default-r01`.
  Other characters than letters, digits, `.` and `-` become `-`. Two cells with the same id are refused.
- A mixed grid with a rule-based example: the sweep drops only `profile` and `llmSeed` there. Two values of `model`,
  `temperature` or `promptVariant` run the same rule-based run twice under two ids.
- `num_ctx` and `think` are no axes. They belong to the profile.

### Campaign

`"campaign": true` refuses, before the first run, a cell that names a `profile` and also sets `temperature`,
`maxActionsPerTick`, `inferenceTimeoutSeconds` or `promptVariant`. The one exception is `promptVariant` on the default
profile. `toolMode` and the seeds are allowed. Without the switch such a cell runs, and its run JSON lists the keys in
`profileOverrides` with `profileMatch` = false.

The check looks only at cells with a `profile`. **A campaign grid names `profile`, not `model`**, or nothing is
checked.

## The modelAcceptance run file

This file loads. It plans 300 cycles and 3 wired runs:

```json
{
  "profiles": ["thinkingcap-qwen-dispatcher"],
  "toolModes": ["INLINED_TOOL_CALLS"],
  "baseToolMode": "INLINED_TOOL_CALLS",
  "stations": { "thinkingcap-qwen-dispatcher": ["prahaHlavniNadraziAI"] },
  "overrides": { "thinkingcap-qwen-dispatcher": { "numCtx": 20480 } },
  "wiredPerRunTimeoutSeconds": 12600
}
```

For `qwen2.5` use the profile `qwen25-7b-instruct`, the station `cervenyUjezdAI` and the override
`{ "promptVariant": "V2" }`.

| Key | Default | What it does, what is refused |
|---|---|---|
| `profiles` | needed | Shipped profile ids: `qwen25-7b-instruct` (default) and `thinkingcap-qwen-dispatcher`. Two models: list both ids, each gets its own result file. |
| `toolModes` | needed | Same names as the axis `toolMode`. `JSON_PLAN` is optional. |
| `baseToolMode` | needed | One of `toolModes`: the mode of the `BASE` cells. |
| `stations` | needed | Per profile: `shuntingLoopAI`, `cervenyUjezdAI`, `prahaHlavniNadraziAI`. A cell is profile x mode x station. |
| `overrides` | none | Per profile: `promptVariant` (default profile only) and `numCtx`. |
| `tools` | all eight V2 tools | A smaller list only for the CI self-check. |
| `items` | `l1`, `l2`, `l3`, `wired`: `BASE`; `perf`: `ALL` | `BASE`, `ALL` or `NONE` per item. |
| `trialsPerTool` | 20 | 1 to 20. Fewer than 20 only for the CI self-check. |
| `l3Cycles` | 20 | Cycles of L3. |
| `perfCycles` | 100 | Cycles of items 6 and 7, 100 or more. `JSON_PLAN` runs at least 200. |
| `samplingSeeds` | `[42]` | Used in `JSON_PLAN` only. |
| `trafficSeeds` | `[0]` | Seeds for every station that the next key does not name. |
| `trafficSeedsByStation` | none | Seeds per station. An unknown station or an empty list is refused. |
| `wiredRepeat` | 3 | Wired runs per seed. |
| `wiredEndTimeSeconds` | 600 | Simulated length of a wired run. |
| `wiredPerRunTimeoutSeconds` | 1800 | One value for all profiles: size it for the slowest. Too short for ThinkingCap: its 8 recorded wired runs took 2051 to 3376 s (6 runs of Order 12 on #1445, 2 runs of
Order 14 on #1448). |
| `historyN` | 0 | Past cycles in the prompt of the wired runs. |

- **At most 3 wired runs per cell:** seeds x `wiredRepeat`. For three traffic seeds set `wiredRepeat` to 1.
- **Prompt reserve:** 1,600 tokens must stay free. ThinkingCap has 92 at its shipped 16384, so it needs 20480. The
  wired runs still use 16384, because the sweep has no axis for it.
- **Every tool needs 20 target states on at least one station of its profile.** vyhybna (`shuntingLoopAI`) has 15 for
  `approve_train` and 5 for `release_hold`, so it cannot be the only station. There these two are `NOT_APPLICABLE`.
- A sampling value such as `temperature` or `num_ctx` is an unknown key. It belongs to a profile.
