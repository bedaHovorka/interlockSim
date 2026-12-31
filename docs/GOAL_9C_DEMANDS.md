# Goal 9C: demands and state left by Goal 9B

**Written:** 2026-12-25 (Issue #1765, Order 15 of Goal 9B). **Parent of Goal 9C:** #1841.

This document holds what Goal 9B hands to Goal 9C. Goal 9C is not planned yet. Its planning session writes the
objective and the task order. The demands of Goal 1B are listed one by one in
[goal9b-demands/README.md](goal9b-demands/README.md).

## Start condition (owner, 2026-12-31)

Goal 9C is planned only when all three are true:

1. all goals planned before it are finished;
2. all bugs are resolved, everywhere, also those in the milestone Goal 9C itself, except #1831 and #1948: these two go
   into a first order of Goal 9C (owner, 2026-12-31);
3. the issues of Goal 9C are the majority of all open issues.

This closes the open point R133. It replaces the two older statements: "after Goals 5, 3B and 12" (drift list of #1434)
and "after #1823" (owner, 2026-12-24; #1823 is closed since 2026-12-27).

## First steps

1. (#1830: done in #1934, for the V2 tools.) Run the tests of #1830 and #1831 on the new Koog version. #1823 says that the Koog source on our path is the same
   in 1.1.1 and 1.5.0, so each gap is tested again before it is called fixed. Check `singleRunStrategy` too.
2. After a Koog fix, test every accepted model again, because the tested agent changes (#1831, box 4). That run is
   #1829.

## Demands that were filed for Goal 9C during Goal 9B

| Issue | Demand | Source | What Goal 9B leaves ready |
|---|---|---|---|
| #1490 | Decide whether the dispatcher learns a strategy from recorded runs | R14 | The Goal 6 run record and the dispatcher run JSON with authors and typed denials |
| #1491 | Route around a track closure or a switch failure | R13 | Typed denials, stable element names, the route cost |
| #1492 | Handle a train that stops on its route | R13 | The planning snapshot, the restricting emergency path, the run watchdog |
| #1493 | Advise train speed to avoid stops (successor of `SpeedAdjust`) | R1 | The planning snapshot with train position, speed and route ownership |
| #1494 | Research whether the simulation can use more than one thread | R15 | The written threading contract; the kDisco findings of Goal 1B SP9 |
| #1495 | Decide whether to reverse a train on a station track without shunting | R11, R12 | The peak timetable, which states its simplification |
| #1496 | Decide on more measures: hold for a connection, cancel a train (divert and overtake moved to #1909, Goal 12) | R13 | The command vocabulary and its ADR, the timetable with train categories |
| #1767 | Emergency release of a route lock as an operator-only command | R60 | The command model, open point P6 of its ADR |

## Scope that left Goal 9B on 2026-12-25 (owner rulings R120 to R134)

| What Goal 9B did not deliver | Issues | Goal |
|---|---|---|
| Praha hl.n. on the 16-train level, 10 seeds with 2 LLM runs each, every run clean | #1756 | 9C |
| Gate G1 and the sign-off of the campaign protocol | #1836 | 9C |
| A model that passes the acceptance test on the V2 tools | #1445, #1737, #1829, #1730, #1446 | 9C |
| `qwen2.5` on the V2 tools | #1804, #1837, #1740 | 9C |
| The LLM arm, the late-and-bunched arm, gate G2 | #1447, #1753, #1754, #1355 | 9C |
| Realistic suggestions and the operator panel; "Apply" moves a train | #1443, #1748 to #1752, #1411, #1412, #1755, #1757 to #1763 | 9C |
| The knot report that the LLM reads | #1441, #1745, #1746, #1747 | 9C |
| Parked leaves, no trigger fired in 7 live runs | #1628, #1739, #1731 | 9C |
| Retire `DispatchAction` | #1709 | 9C |
| Koog gaps | #1830, #1831 | 9C |
| Translator pins, blocked-by in the kernel, the knot fixture | #1741, #1742, #1743, #1744 | 4 (#660) |
| A train without a planned track can be sent to a track with no way to its own exit | #1808 | 4 (#660) |

Links across goals: #1745 and #1762 wait for #1743. #1808 waits for #1743. #1412 waits for #1745.

No model and no Koog are needed for #1748, and for #1741 to #1744 and #1808 in Goal 4.

## The shipped agent state

- `qwen2.5:7b-instruct` is the default profile. It runs on the V1 tools and is not provisional.
- `thinkingcap-qwen-dispatcher` runs on the V2 tools. It is provisional: **no model passed the V2 acceptance test.**
- Koog (1.1.1 and 1.5.0) drops a tool call that comes beside text after a tool result (#1830), and drops earlier reasoning (#1831).
  Since #1934 (2026-12-30) our own wrapper repairs #1830 for the V2 tools; the V1 tools still lose the call.
- The ThinkingCap prompt token factor ships as 1.0. Measured values go up to 1.194.
- `expectedModelfileSha256` is not set, so `profileMatch` proves no identity.
- `DispatcherMode.MANUAL` is monitor-only. The "Apply" button is disabled. The Goal 9A resolver classes still exist.

## Valid and stale results

**Identity of the last state:** commit `4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb` (tag `goal-9B-final` will mark the last
commit of Goal 9B), jar sha256 `af28e7c1f153b3e3ea252aab15d2cf374661c746023bb5d9cf09015b7ec1365b`, Koog 1.1.1, Ollama
0.40.9, model id `370bb6a4da10`, Modelfile sha256 since #1835
`8c119d17bbc18b262ef00e1624786c85090c01675dc3a13a530be651cb5b9d82`, `historyN` 0, `num_ctx` 20480 in the trials and
16384 in the wired runs. Trial corpora, sha256: Praha
`5ec38f606d67bb8c062024ad7466c838629613717898777431335f8bca4bb8de`, Červený Újezd
`6bb349820c61225301ceb74dfdb890341d6433418185d104cc9856092beb65f6`, vyhybna
`dbab7636fc7dc8c10e6471dc92c116e7a7afa1329f6b10cc6e49e060b2b6c443`.

A number expires with its jar, its profile or its Koog version.

- **Stale, measure again:** every L1 to L3 verdict and every lost-call count (the corpora changed with #1833); round 1
  of `qwen2.5` (before #1833, so take a new baseline before round 2); the rate 0.217 and the 42 h and 138 h that
  follow from it.
- **Still valid:** the prompt token factor of ThinkingCap on Praha, 1.163 to 1.194, while the model id and
  `PromptTokenEstimate` do not change.
- **Ticked preparation boxes of #1829** hold for the jar of `4b2dcd625` only.

## Numbers of the live runs

All runs used the **provisional** ThinkingCap profile.

### Order 12 (jar `c32955685`, before #1833)

[Source](https://github.com/bedaHovorka/interlockSim/issues/1445#issuecomment-8049629271)

| | Planned | Measured |
|---|---|---|
| Whole slot | about 14 h, 20 h reserved | 7 h 44 min |
| L1, L2, L3 (400 cycles) | about 2 h | 1 h 44 min, about 16 s per trial |
| Items 6 and 7 (300 cycles) | 1 h 40 min | 1 h 10 min |
| One wired run of 600 simulated s | about 1 h 40 min | 39 to 56 min, mean 48 min |
| Simulated s per wall s | 0.1 | 0.178 to 0.256, mean 0.21 |
| Cycle p95, wired | 36 s (profile) | 16.6 to 24.6 s |
| Stale share | above 5 % expected | 0 % |
| Lost calls (#1830), trials | not known | INLINED 4, NATIVE 7 in 200 trials each |
| Timeouts, reruns | - | 0, 0 |

### Order 13 (jar `c32955685`, before #1833)

[Source](https://github.com/bedaHovorka/interlockSim/issues/1448#issuecomment-8063220667)

| Number | Planned | Measured | Source |
|---|---|---|---|
| Wall time of one run | 15 h (rate 0.1) | 6.92 h | `wallSeconds` |
| Simulated s per wall s, 16 trains | 0.1 | 0.217 | end time / `wallSeconds` |
| Simulated s per wall s, 8 trains, 600 s | none | 0.178 to 0.256 | Order 12, #1445 |
| Expected p95 cycle latency | 36 s | 21.5 s | profile / `latencyP95Ms` |
| Cycles per 5400 s run | up to 2700 | 2178 | `totalTicks` |
| Model calls per cycle | none | 2.01 | derived |
| Timeouts | none | 0 | `cyclesTimedOut` |
| Lost calls | none | 16 of 2234 | capture |
| Reruns | up to 1 without a new word | 0 | machine log |
| Stale share | trigger above 5 % | 0 % | `cyclesStale` |
| Largest prompt | 16384 (`num_ctx`) | 3864 | `promptEvalCount` |
| Repeated `SetRoute` | none | 22 of 55 (Order 12: 74 of 171) | `commandStream` |

### Order 14 (jar `4b2dcd625`)

[Source](https://github.com/bedaHovorka/interlockSim/issues/1445#issuecomment-8071585618)

| Figure | Order 12, seed 0 | Order 14, seed 0 | Order 12, seed 1 | Order 14, seed 1 |
|---|---|---|---|---|
| Next cycle on a picture that lacks the last command | 17 of 31 | **0 of 19** | 27 of 43 | **0 of 25** |
| `SetRoute` repeated from the cycle before | 11 of 27 | **0 of 16** | 14 of 31 | **0 of 16** |
| `ApproveTrain` repeated from the cycle before | 4 of 12 | **0 of 8** | 6 of 14 | **0 of 8** |
| Refusals `ROUTE_ALREADY_HELD_TO_SAME_TARGET` | 8 | **0** | 8 | **0** |
| Run end | natural | natural, 8 exited, 0 wrong | natural | natural, 8 exited, 0 wrong |
| Sim seconds per wall second | 0.256 | 0.293 | 0.195 | 0.211 |
| Wall time | 2345 s | 2051 s | 3079 s | 2846 s |

## Rulings in force

- R6: every run of an exit campaign is clean; expiry and sweep count. R7: a watchdog stop is a failed run.
- R50: a run is rerun only on a recorded infrastructure signal.
- R58, R61: the operator panel and #1709 are built after the exit campaign. R67: no wall-time limit is declared.
- R114: the bars do not change, and a call that Koog drops is a miss. R116: `INLINED_TOOL_CALLS` runs first.
- R123: every Koog gap and everything that waits for one is Goal 9C.
- **Freeze rule** (#1841): the V2 cycle message and the trial corpora do not change from the acceptance run (#1829) to
  the end of the exit campaign (#1756). #1808 and PR 2 of #1745 write the corpora again, so they land before that run.
- Gate G1 and both sign-off comments of the campaign protocol are posted on #1841.
- Before the sign-off, no live model drives a #1489 example
  ([protocol](GOAL_9B_PRAHA_CAMPAIGN_PROTOCOL.md), not signed).

## Open points that have no issue

1. The seed test of #1727 was never measured.
2. The manual GUI check of 2026-12-25 did not prove "Stop during a running model call".
3. Two refusals of Order 14 were not classified: `NO_ROUTE_HELD` and `TARGET_NOT_TOWARD_OWN_EXIT`.
4. The shakedown run showed 8 standstills of about one minute, against "never waits" in `DispatcherPacing`.
5. The run JSON does not record `provisional` or the Koog version in `modelProfile`.

## Evidence

Everything in this section is **on one machine only**. No evidence branch and no patch branch is pushed (R132).

- Folders: `~/.cache/interlocksim-o10`, `-o11`, `-o12`, `-o13`, `-o14`.
- Local branches: `o11-1808-wait-all-trains` (`7246c6c36`) and `o12-1830-lost-tool-call` (`8b6ab10c9`).

sha256 of the run scripts, relative to `~/.cache/`:

```text
ddc90dc0194e4bb2c1b9dea8cc0da626fccbd3ba1db73ba9b8649df9592956d8  interlocksim-o10/1736/classify.py
0f7fb81d3ac2cc957b56c9ce28c277d87a21ec571c8714b9120388362da673b7  interlocksim-o10/1736/extract.py
92fb16edfc2fd482165c00ed1b9d9a656198d94d4accc5996b1f379ab0af98d5  interlocksim-o10/1736/probe/probe.py
ed8afb075d2a2b63f3f10387de6bf869842b8d3b41bbd3db7809b4df01fb0591  interlocksim-o10/1736/probe/probe2.py
1ef93ab54628fb9a47bf726e87ecbf1e4e4a09f20a5f2766e95ac2f838a1cc50  interlocksim-o10/1736/probe/proxy.py
29a8220509cd1a4ebc1033599c7b92d025f46d332e37750019d29f51d0ff7cec  interlocksim-o10/1736/progress.py
3558d55b85f311f0213de22e4dc7ba409cfa3d7dd6d28f2fb82c56b17a2fe76a  interlocksim-o10/1736/progress2.py
d96afbb2b9daa088eaed60aa96f15abe754122f13db9bb1de43d81d7e7d24d92  interlocksim-o10/1736/row.py
3a1dc66e690ab7a006ee9969537439a9fb49e6b130276d73d5f213b0546c4ef9  interlocksim-o10/1736/run-v1.sh
0fbdcb9c83726d26663bee007c112074a1adc434947368338ccc6bb6aa522b15  interlocksim-o10/1736/run.sh
1b3f5dcb62c2076d4301d3233be4f96194647ba4a38fa5c813b8cfc8a8216e46  interlocksim-o11/1807/retained.py
f87b5e5eda343e4f86e5561b2cfd3513eba24054ae6ac06331531f282ac4d2fa  interlocksim-o11/rulings/split.py
5860cc9789368bffde51c8085e129721e540ac5f818becfb1330f83baf97d57e  interlocksim-o11/scripts/bars.py
2a31c4456f920a446af54ab2072bd081d28c0e734838af374f231926db810858  interlocksim-o11/scripts/classify.py
25c326a98d154d51145cc042ac628062b1c89c37ad160256a3fbeaed58113c3c  interlocksim-o11/step2/run.sh
b32f2dd70e061c004e2ff99c59edde7bd427fbd20d2b45499f447e5e74514f97  interlocksim-o11/step3/pre.sh
f541771ef7d3e33a5e727ea76d64be8b869399239c7a655ea74df31d04d6c5ef  interlocksim-o11/step3/run-screen.sh
eef18064fe310adf92f32eb5b463381a3a985865af73183a93bdcc879d7cc9cb  interlocksim-o11/step3/screen.py
72a83cd55ea4b860fc28d70c280b340e4a473468c65ca49c74a99c537bb64ec4  interlocksim-o11/step4/run4.sh
fecc5453b7b4219ed72b92bcba19273e5a64baa41a3cc2368a9335aa07dad831  interlocksim-o11/step5/run5.sh
8c8f00508c430af44c016cfdd12c7b715ff04f820b03a9bc5bf59065fa0d0f7a  interlocksim-o11/step6/run6.sh
0c79aaaf3d4ccf095132194d2cd1c7b548d930f8f7cf4fc9d45b296d40e27117  interlocksim-o11/step7-prefinal/run.sh
0a4e6677533b1676a3208c3026fe68340c51e011b38916be12250d57a102981b  interlocksim-o11/step7-prefinal/table.py
595ce2086c2f60ff703f5db817ec6d2861369e60b153105f847816a884913270  interlocksim-o12/check/check.sh
72bf81201089acc5c465383edc0eea18abcba1696d05b258c00873a3b841ac9e  interlocksim-o12/run/ci-bar.sh
c4530eee68b146548dbc1ce849120703cf82c05fb45a26d61e982ad0f543d6bf  interlocksim-o12/run/ci-progress.sh
32a0827bf917da5f0e0f586ef399e489d493027625aa873ba44d8cd9d7dea3a9  interlocksim-o12/run/cold-warm.py
561e0e54ec55895973f432536654e6b556711d0f22e07ddb894554483164c2fd  interlocksim-o12/run/contradiction.py
d536d21b10aeefac41c5f09b074dd69745c8408f90dfcbaf4dc4ee8f04829ff9  interlocksim-o12/run/logger.sh
2c5ee9174bd7c494118a33b78123329da07ec28c254614b6ac222095e9d2f06b  interlocksim-o12/run/perf.py
defa70fd2a505907e1f9d43d562c139b23839e2a5c09ee6a92dbecab61212d52  interlocksim-o12/run/progress.py
8727428aa2861b73965da651abe2b81d0c80662a4e40a9db3eca21e720870f22  interlocksim-o12/run/run.sh
a494385cd4b1139916ac4ce071fae032d6117f95990505d83f95662073f1b9bd  interlocksim-o12/run/start.sh
d1317fc5a53a5bc64eb1de16c8d8d7f04a53d272e5c23ff378b63d2ba557fea4  interlocksim-o12/run/token-factor.py
aa0689d6a76db5d953b2c873b781df7bf7f0da7659d39a3df624994cefd47688  interlocksim-o12/run/watch.sh
144d826e9639ef8bab7b42b066f6cf187afebdf8093fa61dc5428908535ed858  interlocksim-o12/run/wired.py
db500427f1dd4341ceb35145107dd9d5e4786636640f2d6f29a30aaa3a44d6ed  interlocksim-o13/gui/gui.sh
76c861bac5be7314c207991fd6a27353295b54daca0a0a8624531a5d7aee9575  interlocksim-o13/gui/shot.sh
fbc1b600ae333c6dbd88f94ce3c8eecfd97341173bafd4c971fc63af9576a762  interlocksim-o13/run/capture.py
7eaff745b35940a3201734c9a6a12df5d309499475b421bf9e8bc5dcf1827153  interlocksim-o13/run/facts.py
b3727de925cc7f3772394980ee347418aea428ffcf14f68759b76f017ac1577a  interlocksim-o13/run/logger.sh
59edf9f81f961c9ae556d5208b9b54a73865738458748b29f27975fb625fc418  interlocksim-o13/run/machine.py
690d597b49b719405b26d835e6edeeb2c7098069f809c955262e2cbbc1b65f9f  interlocksim-o13/run/progress.py
250504d864e4db5841a520d049eaf1cc96500d0538d9018f991861402b8911e6  interlocksim-o13/run/run.sh
b87a43caf65661932bbfccb96b91db55d5a88176e14e1fe05a80ed664f4fb214  interlocksim-o13/run/start.sh
90713514e8625e07d8ed377854f807ad94e7deae0361652c77577ca84a7b9a8e  interlocksim-o13/run/watch.sh
1646300c7af53a5730adab61abdb5091da557bcd0eeda9ecbdba8dd2ba3ca279  interlocksim-o14/check/screen.py
703286526336d248f5a7fe0be6450c894d017770674ceeec5bfa83f5fff368c6  interlocksim-o14/env.sh
5385193d2cb0f996b4417b94510247a3ac0c76e818b626fed720e975bd3dfff6  interlocksim-o14/run/check.py
cd056c3ab5d143b215402fa5b425fb4a85dc88a5cec6a866f3ed30275b0b07c9  interlocksim-o14/run/cold-warm.py
1548a083caa41feef28d3c9466fe02fe8d54e23848bf629f7b79afae0a00c766  interlocksim-o14/run/contradiction.py
d536d21b10aeefac41c5f09b074dd69745c8408f90dfcbaf4dc4ee8f04829ff9  interlocksim-o14/run/logger.sh
5450729b84657c84d38ea11820c7939199ad58845b914035204fc7b78eb8cbb1  interlocksim-o14/run/perf.py
8a2cb63132d1d21490c867aeb89e8f5f51c15deb2c588eea2bad1bd63a2116a5  interlocksim-o14/run/prepare.sh
aa7a28b3bb539ff165b58fd22771069a95bfe4bfebafb4c62c081629c2c0ddcf  interlocksim-o14/run/progress.py
7c34a2dbdd4ac81f3cfbf5cfd0c58c326beac00a8805bd8214315c713813d741  interlocksim-o14/run/run.sh
a56745e667cd88d2ae2efb99ac05fac1708d65a41b1793f210d1290584792fe1  interlocksim-o14/run/start.sh
dbd3972ec511a8931c71894f4f08d03b4d45904ee2f25ba634dd80050f47b6e5  interlocksim-o14/run/token-factor.py
24f324a2fd03b23f964de974c278f45a29c1e661f98252b38c02c376202e3914  interlocksim-o14/run/watch.sh
a2740a8d25473ff19ef8a984b534c6ed3854efa45f73543d62154854b2b1427b  interlocksim-o14/run/wired.py
```
