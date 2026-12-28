# The #895 re-baseline of the rule-based control arm

The check that a change did not move the rule-based control arm. Goal 1B and Goal 9B used it as a gate, and later
goals use it too. Old pull requests and documents call it "the #895 bracket" or "#895 re-baseline".

## Rule

Run the same grid on the base commit and on the head commit. Every column of the base arm must equal the head arm.
Every run must end `NATURAL_COMPLETION`, pass the control gate and be C7 clean. A column that moves is a finding about
the change, not a new baseline.

## Grid

Manual `aiSweep` control arm, with no live model:

```
endTimeSeconds 600, repeat 10, perRunTimeoutSeconds 900
axes: example: ["shuntingLoop", "cervenyUjezd"]
```

The other axes keep their defaults. Sum the railway outcomes over the 10 runs of an example. See
the skill [dispatcher-run](../.claude/skills/dispatcher-run/SKILL.md) for how to start `aiSweep`.

## Columns

Runs, journeys, entered, exited, max concurrent, block transitions, conflicts, failed reservations.

## Figures on record

These are history. Compare a change with its own base arm, not with this table.
`ControlArmGoldenOutcomeTest` pins the per-run figures that CI checks.

| Example | Journeys / entered / exited per 10 runs | Block transitions | Failed reservations | Recorded |
|---|---|---|---|---|
| `shuntingLoop` | 150 / 150 / 150 | 300 | 20, then 0 | [SP12](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP12-routing-decomposition.md) (2026-10-28); [SP10](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP10-praha-llm-dispatcher.md) |
| `cervenyUjezd` | 180 / 190 / 170 | 380 | 100 | [SP11](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP11-exit-calibration.md), before the capacity change of #1303 |
| `cervenyUjezd` | 190 / 190 / 190 | 380 | 10 | [SP10](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP10-praha-llm-dispatcher.md) (687a136c and 9808badf) |
