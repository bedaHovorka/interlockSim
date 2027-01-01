---
name: gui-acceptance
description: Use when an agent must start, see or operate the Swing GUI of interlockSim - an acceptance test of the simulation by the station-dispatcher, of the editor by the railway-civil-engineer, or a GUI test by the qa-engineer - or when a task needs a screenshot of the running program. Not for a start that the owner wants on the real screen, and not for the automated Swing tests.
---

# GUI acceptance

## Why

An agent that starts the GUI in the normal way opens it on the owner's screen and moves the owner's mouse. The script
`gui_session.sh` gives each test a screen of its own that nobody sees (Xvfb), on Linux only. It works only on the
display that it started, and it stops only its own programs.

Two questions, two kinds of test. **FAT** (`qa-engineer`): does it work as specified, and is it
usable and accessible in general? **UAT**: can a professional do the
job with it? The simulation belongs to the `station-dispatcher`, the editor to the `railway-civil-engineer`.

## Before you call the agent

1. The calling session builds the jar (`./gradlew :desktop-ui:shadowJar`) and copies it out of `build/`, because a
   rebuild changes the jar under a running program. A tester does not build.
2. Give the role, the scenario, the absolute paths of this file and of the jar, its commit, and a folder under
   `~/.cache/<session-topic>/`, one for each tester.
3. Not during a live LLM run, a measurement or a gate: it uses the CPU (an example with "AI" in its name also uses
   the GPU).
4. An example with "AI" in its name uses the GPU. Name it in the task with its minutes, and follow steps 1 and 3 of the
   skill `dispatcher-run`: at most 15 minutes from `start` to `stop` without an approved plan (wall time; the 15 live
   minutes of step 1 still count over all reruns of the same question), and not beside a gate.
   A GUI trial is never a measured run.

## Steps for the tester

```bash
G=<absolute path>/.claude/skills/gui-acceptance/gui_session.sh; D=<your folder>/s1    # again in each Bash call
$G start $D --jar <jar> -- exampleGui shuntingLoop 3600     # or: -- edit
$G start $D --jar <jar> --file <path>/loop.xml -- simgui loop.xml   # a layout from a file
$G shot  $D $D/01.png                                       # a new name each time; open it with Read
$G click $D 446 169; sleep 0.5; $G shot $D $D/02.png        # also: key, type, drag
$G stop  $D
```

1. Write down the tasks of your role before you look at the screen.
2. Start. Each start gets a new folder (`s1`, `s2`), because a second start overwrites the log. The program
   runs in `$D/work`, and `simgui` reads only files there: `--file` copies them in. In a file dialog, type an
   absolute path into your own folder (`$D/<name>`). Save layouts only into your own folder, and name every `shot`
   only inside that same folder. Start no "AI" example that the task does not name.
3. Work in a loop: take a picture, read it, do one action, take the next picture. The table below saves
   time, but check each position in a picture of this session before you click it.
4. Wait 0.5 s after a click, and 1.5 s after a dialog or a file. "Step Time" runs at the chosen speed: 20 s at 1x take
   20 s. The simulation runs on while you read: pause it before you study a picture. Your own slowness is no finding.
   The dispatcher also works during "Step Event" and "Step Time". It decides at a control step (every 2 s of simulated
   time), so a single "Step Event" can pass without a decision. An "AI" example can run slower than the chosen speed.
   A layout from a file has a dispatcher and no end time: end the run with "Stop". At the start, notices about crossing
   tracks or a missing entry signal can open the tab "Warnings" and note the first one in the status bar for 10 s (a run can overwrite it early): this is no finding. If the layout does not fit the
   dispatcher, a dialog names the reasons: take a picture, then close it with OK or `Return`. That run has no dispatcher
   and can end at about 199 s with FATAL "no route extension" in `app.log`. On a long layout a run with a dispatcher can wait long: a train waits as long as a train
   ahead can still clear its route (#1976), and such a wait does not end the run by its length. With a dispatcher
   the run ends at a standstill only — for 60 s without a break no train ahead can clear its route, or the train's own route stays free and unset (the second error adds "A route is free, but it is not set."), never before 180 s of waiting. One WARN per run in `app.log` names a normal wait that reached 600 s. A run can also end with DISPATCHER_IDLE when the dispatcher leaves work undone (for example a free route that nobody sets); report such an end with its app.log. After your "Stop" the dock shows "End: MANUAL_STOP":
   no finding. An error shows "End: TERMINATED_EARLY" and, in the failure row, one sentence with the time and the cause,
   for example "Run failed at 00:03:18.400: Train #1 waited 180 s at signal S1 and no route was set."; at a standstill
   it names the train and its signal or entry. The same sentence stands in the row's tooltip (the harness cannot open
   tooltips: report what the row shows). A failed run without such a sentence shows the short line "Failed: ..." there
   instead (for example dispatcher idle, engine stalled, dispatcher failure bound or STARVED). Look for the details in
   `app.log` (#1957).
5. If a command fails, read its message. "has ended" or "app ended" is a finding if you did not end the program:
   read `app.log` in the session folder. This is the only log that an acceptance test reads. "not found", "cannot
   write" or "wrong arguments" is a mistake in the call and no finding.
6. **Always `stop`**, also after a failed step. Exit code 0 is the proof that nothing is left. After a failed `start`,
   "no session" is normal. Report any other message. Never use `pkill` or `killall`: they hit the programs of others.

Never call `xdotool`, `import` or the jar directly, and never set `DISPLAY`.

## Where things are

Screen 1600x1000, window at its default place (jar of 2026-12-30). If a picture shows something else, trust the picture.

| Thing | Where |
|---|---|
| Stop, Pause / Play | 376,169 and 446,169 |
| Step Event, Step Time (only in Pause) | 514,169 and 614,169 |
| Speed 0.1x, 0.5x, 1x, 2x | 1205 / 1280 / 1356 / 1430, 273 |
| Speed 5x, 10x, 50x | 1205 / 1280 / 1356, 304 |
| "Why this route?" | 1235,674 (close the dialog with `Return`) |
| Dispatcher: Mode | 1302,640 (1302,601 before a run) |
| Menus File, Simulation, Help | 137 / 195 / 254, 107 |
| File: Open, Save, Save as, Exit | 137, then y = 131 / 152 / 173 / 198 |
| Editor: signals, switches | x = 444 to 668 and 710 to 934, 8 each, about 32 apart, y = 133 |
| Editor: line ends (InOut), "Show Grid" | x = 975 / 1007 / 1040 / 1071, and 1134, y = 133 |

- The time and the state are at the top left. `t =` under "Metrics" can be minutes behind them.
- Scroll: `click $D <x> <y> 4` (up) or `5` (down). Some panels on the right are below the visible part. The table holds
  only for the default window size.
- "Delta": click the field, `key $D ctrl+a`, `type`, `key $D Return`. There is no command for a tooltip.
- To start in Pause (`exampleGui`, `simgui`): `JAVA_TOOL_OPTIONS=-Dinterlocksim.gui.startPaused=true $G start ...`
- Editor, place: click the icon, then an empty cell. The centre of cell (column, row) is about (130 + 16 x column,
  159 + 16 x row) while the canvas is not scrolled. In a run the canvas is about 38 px lower.
- Editor, connect: click one element, then the other. `drag` does not connect. The ends must face each other. It
  works also while an icon of the toolbar is still selected. A refused connection says why: they are already
  connected, the elements are next to each other, no free ends fit together, or no free way for a track.
- On open, on save, and at the start of a run, the program can warn about a line end with no entry signal: rows in the
  tab "Warnings" and a note in the status bar for 10 s. It never blocks: the file saves unchanged (the note comes
  beside "✓ Saved: ...") and the run still starts. This is no finding. The note goes away after 10 s; the rows stay
  until the next open, save or start.
- Editor, delete: `click $D <x> <y> 2`. It also removes the tracks beside the element, without a question. Right click:
  Rename and Delete. The red box on the last element does not mean "selected".
- File dialog: click the field "File Name" (840,251), `type` an absolute path, then `key $D Return`.

## Report

- What was tested: commit of the jar, scenario, role, and the tasks with "possible", "possible with effort" or "not possible".
- Per finding: the steps from a clean start, what you expected, what you saw with the name of the picture, how often,
  "fault" or "wish", and what it costs in the work. A suspected cause stands apart.
- What you did not test. Judge from the screen: a look into the code or the log is named as such.

Findings go to the role that owns the topic: a railway rule to the `railway-civil-engineer`, timing, physics or
reservation to the `traffic-simulation-expert`, a fault against the specification to the `qa-engineer`, a cause in the
GUI code to the `kotlin-tech-lead`. The calling session repeats a finding once before it becomes an issue, looks
for an existing issue first, and files only what an approved plan or the owner allows; the rest stands in its report.
An acceptance is advice. It never says that a run is safe, and it is no pass mark.

## Keep this skill current

A tester reports a wrong position, and the calling session corrects the section "Where things are". The part of `gui_session_test.py` that
uses the real program is not in the gate: run it after a change of the script or of the toolbar, with
`GUI_SESSION_TEST_JAR=<jar>`. Changes to the script follow the rules for scripts in `TEAM.md`.

## Red flags

| Thought | What is true |
|---|---|
| "The picture is black, so the program has ended" | Then `shot` fails with exit code 2. The window is closed or minimised: say what you did before. |
| "I know from the code that the route is locked" | A user has only the screen. Not visible is a finding. |
| "I click once more, perhaps it was slow" | Take a picture first. The first click can still be at work. |
| "The program hangs, I stop here" | `stop` first, or it runs until the next restart of the computer. |
