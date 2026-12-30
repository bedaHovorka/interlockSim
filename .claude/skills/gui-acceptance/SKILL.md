---
name: gui-acceptance
description: Use when an agent must start, see or operate the Swing GUI of interlockSim - an acceptance test of the simulation by the station-dispatcher, of the editor by the railway-civil-engineer, or a GUI test by the qa-engineer - or when a task needs a screenshot of the running program
---

# GUI acceptance

## Why

An agent that starts the GUI in the normal way opens it on the owner's screen and moves the owner's mouse. The script
`gui_session.sh` gives each test a screen of its own that nobody sees (Xvfb), on Linux only. It works only on the
display that it started, and it stops only its own programs.

Two questions, two kinds of test. **FAT** (`qa-engineer`): does it work as specified? **UAT**: can a professional do the
job with it? The simulation belongs to the `station-dispatcher`, the editor to the `railway-civil-engineer`.

## Before you call the agent

1. The calling session builds the jar: `./gradlew :desktop-ui:shadowJar`. A tester does not build. Give the commit of
   the jar in the task.
2. Give the role, the scenario, the path of the jar and an empty folder for the session under `~/.cache/<session-topic>/`.
3. Not during a live LLM run or a quiet window: it uses the CPU. An example with "AI" in its name uses the GPU: it
   needs the rules of the skill `dispatcher-run`, and a GUI trial is never a measured run.

## Steps for the tester

```bash
G=.claude/skills/gui-acceptance/gui_session.sh      # absolute path if you are in another folder
$G start <dir> --jar <jar> -- exampleGui shuntingLoop 3600     # or: -- edit
$G shot  <dir> <dir>/01.png                          # then open the picture with Read
$G click <dir> 446 169                               # also: key, type, drag
$G stop  <dir>
```

1. Write down the tasks of your role before you look at the screen.
2. Start. File arguments after `--` are absolute paths, because the program runs in a folder of the session.
3. Work in a loop: take a picture, read it, do one action, take the next picture. Never use a coordinate that you
   did not see in a picture of this session. The table below only saves time.
4. Wait 0.5 s after a click, and 1.5 s after a dialog or a file.
5. Exit code 2 says that the program or the session has ended. Read `<dir>/app.log`, then `stop`. This is a finding,
   if you did not end the program yourself.
6. **Always `stop`**, also after a failed step. Then check that no process of your folder is left.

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
| Menus File, Simulation, Help | 137 / 195 / 254, 107 |
| File: Open, Save, Save as, Exit | 137, then y = 131 / 152 / 173 / 198 |
| Editor: line ends, "Show Grid" | x = 975 / 1007 / 1040 / 1071, and 1134, y = 133 |

- The time and the state are at the top left. `t =` under "Metrics" is behind them.
- To start in Pause: `JAVA_TOOL_OPTIONS=-Dinterlocksim.gui.startPaused=true` before `start`.
- Editor, place: click the icon, then an empty cell. The centre of cell (column, row) is about (130 + 16 x column,
  159 + 16 x row) while the canvas is not scrolled.
- Editor, connect: click one element, then the other. `drag` does not connect. The ends must face each other.
- Editor, delete: `click <dir> <x> <y> 2`. The red box on the last element does not mean "selected".
- File dialog: click the field "File Name", `type` an absolute path, then `key <dir> Return`.

## Report

- What was tested: commit of the jar, scenario, role, and the tasks with "possible", "possible with effort" or "not possible".
- Per finding: the steps from a clean start, what you expected, what you saw with the name of the picture, how often,
  "fault" or "wish", and what it costs in the work. A suspected cause stands apart.
- What you did not test. Judge from the screen: a look into the code or the log is named as such.

Findings go to the role that owns the topic: a railway rule to the `railway-civil-engineer`, timing, physics or
reservation to the `traffic-simulation-expert`, a fault against the specification to the `qa-engineer`. The calling
session repeats a finding once before it becomes an issue, looks for an existing issue first, and files only what an
approved plan or the owner allows. An acceptance is advice. It never says that a run is safe, and it is no pass mark.

## Keep this skill current

The evidence is #1936: a probe, a test of the script by the `qa-engineer`, and the trials of both roles. When the GUI
moves a button, correct the table in the same pull request. The part of `gui_session_test.py` that uses the real program
is not in the gate: run it after a change of the script or of the toolbar, with `GUI_SESSION_TEST_JAR=<jar>`.
Changes to the script follow the rules for scripts in `TEAM.md`.

## Red flags

| Thought | What is true |
|---|---|
| "The picture is black, so the display is broken" | The program has ended. Read `app.log`. |
| "I know from the code that the route is locked" | A user has only the screen. Not visible is a finding. |
| "I click once more, perhaps it was slow" | Take a picture first. The first click can still be at work. |
| "The program hangs, I stop here" | `stop` first, or it runs until the next restart of the computer. |
