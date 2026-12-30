---
name: disabled-tests
description: Use when the owner asks to solve, review or list disabled tests, commented out asserts, skipped tests or tests that check nothing in interlockSim
---

# Disabled tests

## Why

A test that does not run, or that checks nothing, looks green. Nobody sees what it no longer guards. The owner wants
the small cases fixed at once, and each remaining cause written down once.

## Steps

1. **Find all of them.** Search the tracked files. Use every line; one search does not find the others. Run each
   line with `git grep -nE '<pattern>' -- '*.kt' '*.java' '*.py' '*.sh' '*.kts'`:

   ```text
   Switched off:    @Disabled|@Ignore\b|@DisabledOn|@DisabledIf|@EnabledIf|@EnabledOn
   Python skips:    skipTest|unittest\.skip|skipIf|skipUnless|mark\.skip
   Silent skips:    assumeTrue|assumeFalse|assumeThat|Assumptions\.
   Commented out:   ^\s*//\s*((assert\w*|fail|expect)\s*[({<]|@Test|@ParameterizedTest)
   Block comments:  ^\s*/\*\s*$      (read only blocks with code; skip license headers and KDoc)
   Checks nothing:  assertThat\(true\)|assertTrue\(true\)
   ```

   Also read for empty test bodies, tests that assert nothing, and an early `return` before the assertions. A search
   cannot find them all; say how you looked. A test that only checks "does not throw" counts when its name or comment
   claims more. A silent skip on a missing file, program or display (a jar, a native binary, a headless machine)
   counts: read the CI workflows, `scripts/gate.sh` and the Docker test stage. If one of them never runs the test, it
   is kind d.
   A run is a run of the CI workflows, `scripts/gate.sh` or the Docker test stage; a manual local run is no cover.

2. **Sort each one into one kind.**

   | Kind | Rule | Action |
   |---|---|---|
   | a. Correct skip | It depends on the operating system, the user (root) or the file system; or it is an opt-in live model check or writer tool enabled by a setting; or another test that runs covers it | It stays. No issue |
   | b. Fix now | One module, no change of public behaviour or golden value, about 1 hour or less | Fix it |
   | c. Disabled by design | The test demands what a design decision excludes | The tech lead rules, for `sim/` and `context/navigation/` the `traffic-simulation-expert`: convert it to a test of the documented behaviour, or keep it with the design issue in the reason |
   | d. Keep disabled | Everything else | Step 4 |

3. **Fix kind b.** Check the open issues first: an issue can need the test to stay green. Convert the test, do not
   delete it. If the new assertion fails, the test found a fault: that is kind d. One exception: an empty test may go
   when another test covers the same thing. Name that test in the pull request. The `kotlin-tech-lead` confirms.
   `kotlin-junior-dev` can do the work. The `kotlin-tech-lead` reviews it. For `sim/` and `context/navigation/` the
   `traffic-simulation-expert` reviews it, and also confirms the removal of an empty test. A fix there that changes
   production code is never kind b.

4. **Write down kind d.** One cause, one issue, in the Backlog milestone, and a source comment with the issue number
   next to each test of that cause. Do not open an issue if:
   - the cause needs a refactoring,
   - the cause belongs to an open goal, or to a stage of an open goal (`LONG_TERM_GOALS.md`),
   - or an open issue exists. Then only add the source comment with its number. An umbrella issue that closes with
     this work does not count.

   A closed goal is closed: it will not implement the bug or task yet, so a cause of it still gets the Backlog issue.

   A case with no issue still goes into the report, with its reason.

   Search open and closed issues before you create one. In a plan session, the plan lists how many issues this step
   can add.

5. **If you are not sure about the kind,** do not guess. Tell the owner the cause or the solution in two or three
   lines.

6. **Report:** a table with test, kind, what was done, and issue number. Run the changed tests and read the result in
   `<module>/build/test-logs/<task>.log`. Then `pr-handover`.

## Keep this skill current

Changes go through a pull request for the owner to approve. A search row that never finds anything, over two runs, stays only if it is cheap. A case that the search missed gets a
new row, with the example.

## Red flags

| Thought | What is true |
|---|---|
| "It passes now, so I delete the test comment" | Run it. A test that asserts nothing also passes. |
| "A headless-safe skip fixes the empty test" | It swaps one silent skip for another. |
| "It is disabled, so it needs an issue" | Not for kinds a and c, and not for the three cases of step 4. |
| "I delete it, it is old" | Convert it. Only an empty test with named cover may go. |
