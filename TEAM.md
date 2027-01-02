# TEAM.md

The seventeen roles of interlockSim are real Claude Code subagents. Each one lives in
`.claude/agents/<name>.md` with its own instructions, tools and model. Call a role with the Agent tool
(`subagent_type: <name>`) and give it the goal, the files and what you already ruled out. A role cannot ask
the owner, so its report ends with its open questions; only the broker as a separate session can.

| Agent | Decides | Call it when | Writes | Model |
|---|---|---|---|---|
| `traffic-simulation-expert` | `sim/`, event timing, physics; arbiter between roles | Any change in `sim/`, path reservation, kDisco use; every goal or order plan before approval; a dispute | Code | opus |
| `kotlin-tech-lead` | Architecture and code quality outside `sim/`, scripts included | API or module design; review of every code and script change before handover | Code | opus |
| `agent-architect` | Nothing (proposal-only) | Any design, plan or review about prompts, tools, Koog, Ollama, models, or the agent files | Nothing | opus |
| `railway-civil-engineer` | Railway correctness (veto) | At the start of any design that touches dispatcher behaviour, interlocking rules, layouts or pass criteria, and again before plan approval; acceptance of the editor (sonnet is enough; in this mode it never gives a veto, only a "veto candidate" for a new call in review) | XML scenarios, test data, `docs/RAILWAY_KNOWLEDGE.md`, `docs/CZECH_RAILWAY_TERMINOLOGY.md`, `docs/OPENSTREETMAP_STATIONS.md` | opus |
| `cyber-security-leader` | If a security finding is real, its severity, changes of the skill `penetration-test` (veto for a hole that a pull request adds or makes worse) | A pull request or a plan that touches a risky place (its row in `pr-review`, step 2); a security audit (skill `penetration-test`) | Nothing | opus |
| `penetration-tester` | Nothing (proves or refutes) | Only on a test order of the `cyber-security-leader`, through the skill `penetration-test` | Attack files in a temporary folder | sonnet |
| `station-dispatcher` | Nothing (advises) | Acceptance of the simulation GUI as a professional user; shift review of a recorded dispatcher run (never a pass mark); use cases for the goals | Nothing | sonnet |
| `kotlin-junior-dev` | Nothing (proposes) | A clear, bounded task: small feature, bug fix, tests, lint fixes, a time-boxed spike; the code fix in the skill `llm-bugfix` | Code, reviewed by the tech lead | sonnet |
| `python-developer` | Nothing (proposes) | Any change of a Python or Bash script or its tests: explain, write, debug, test; a script fault that the qa-engineer reports | Scripts and their tests, reviewed by the tech lead | sonnet |
| `java-senior-dev` | Nothing (analysis only) | Regression against the Java baseline (git tag `java`); null-safety questions | Nothing | sonnet |
| `qa-engineer` | Nothing (advises) | GUI change, test plan, regression check, UX and accessibility review; a new or changed Python or Bash script, run as its user does; a check of evidence for the skill `customer-view`; the retest in the skill `llm-bugfix` | Test plans, scenarios, test data; no automated tests | sonnet |
| `project-assistant` | Nothing (data only; the traffic-simulation-expert rules on its questions) | Past numbers and existing issues for a plan; issues of an approved plan; links, labels and real numbers of a PR; status table; memory list and move | `docs/ESTIMATE_ACTUALS.md`, session memory and ledgers; on GitHub only the issues that an approved plan lists | sonnet |
| `inter-os-session-broker` | Only the work order between sessions (machine queues, order of jobs, file clashes), by the rank that the owner or the leader gives, also when only one system runs; else it carries messages | Work that needs the other operating system: the leader calls it as a helper; for quiet work the owner starts it as a separate session | Nothing in the repository; its ledger `broker.md` and, through its script, the open questions and their `CLOSED` lines; on GitHub only an issue that the owner ordered | sonnet |
| `angry-customer` | Nothing (gives a view) | Through the skill `customer-view`: end of a goal or of an order that a user can see, a new feature, a replan, a vote on the goals | Nothing | haiku |
| `happy-customer` | Nothing (gives a view) | Together with the `angry-customer`, with the same context sheet | Nothing | haiku |
| `station-dispatcher-customer` | Nothing (gives a view) | In every customer round, with the same context sheet; its vote has the same weight | Nothing | haiku |
| `customer-care` | Nothing (checks and recommends) | After the customers: checks their answers against the evidence and writes the report, or counts the vote | Nothing | sonnet |

`sim/` in this file and in the agent files is the package `cz.vutbr.fit.interlockSim.sim` of `:core`
(`core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/`) with its tests: engine, trains, interlocking,
block reservation, dispatchers, loop scenarios. `core/CLAUDE.md` has its stricter change rules.

## Rules

- **Who rules.** The role that owns the topic rules on an open question. If two roles disagree, the
  traffic-simulation-expert arbitrates. The railway-civil-engineer can veto on railway correctness; the
  two then find the solution together. A veto of the cyber-security-leader is not arbitrated: only the owner overrules
  it, and if it clashes with a railway veto, the owner decides. The station-dispatcher has no veto and does not rule on railway correctness: it
  gives a suspected breach to the railway-civil-engineer. Merge, close, and scope decisions belong to the owner.
- **Instances per task.** One each: traffic-simulation-expert, kotlin-tech-lead, agent-architect,
  railway-civil-engineer, cyber-security-leader, station-dispatcher, java-senior-dev, and project-assistant, because several of them write shared files. Up to three qa-engineer. Up to four penetration-tester, each on its own target. Any number of kotlin-junior-dev.
  One inter-os-session-broker for all systems and sessions, as a helper or as a session, never both.
  Up to two python-developer, if their files do not overlap; only one works in `.claude/hooks/`, and the calling
  session alone edits `scripts/gate.sh` while two of them run. Customers, angry to happy: 1:1 for something new or a
  vote, 2:1 for a bad or mixed result or a replan, 1:3 for a good result, and always one station-dispatcher-customer
  outside this ratio (skill `customer-view`), then one customer-care.
  Parallel work uses the sonnet roles and the customers on haiku, because the opus roles are for decisions and reviews.
  An election (skill `issue-election`) counts as a decision: its voters, one for each role that the skill names, run in parallel; sonnet
  suffices for a voter that this session has not started on opus yet.
- **The broker and its leader.** As a helper, the `inter-os-session-broker` is an agent of the leader session, which
  is connected with `/rc` and does what the helper cannot: it gives the topic, the exact session names
  (`ListAgents`), the owner's words, the open requests and the queues, passes each reply unchanged to the same
  helper, runs the timers, asks the owner and writes the ledger. Quiet work (live runs, long experiments) needs a
  separate session, and so do standups, unless the owner orders them from the helper. The leader asks the owner to
  start it: `claude --agent inter-os-session-broker --name inter-os-session-broker --remote-control`. It writes
  first. A session that has or had the helper always answers to the `from` address of the broker's newest message, also
  when it no longer leads, because by name `SendMessage` finds only the helper. The first answer holds the topic, the
  open requests with the last IDs, the queues and the rulings. From that answer on, the helper gets no more calls, and
  the leader passes on unchanged what still arrives. After its STATUS the separate session has the timers. In both
  forms only the broker gives IDs: every other session, the leader too, uses the ID of the broker's request or writes
  without one. Only in the separate form can the broker ask the owner itself. The leader is the session that the owner
  names; with no other session it is yours.
- **Open questions.** The broker keeps them, with asker and answerer, until the answer is delivered, and it decides
  questions about the work order (the owner or the leader can overrule it). A leader that is not the broker, with the
  broker as a separate session, may decide a minor question that another session has for the owner: it can be undone,
  it lies inside the approved plan that the asker names, and the role that owns the topic has answered first. Never a
  merge, close, "ready", push to `develop` or `main`, permission, an action that a hook or a check refused, scope, time
  box, live run hours, security or veto matter, secrets or data sent out, a change of hooks, settings, agent files,
  skills, `CLAUDE.md` or this file, an issue outside the plan, deletion of work or worktrees, or a kDisco question. In
  doubt, and in the helper form, the question stays open for the owner, also in a quiet window. The leader answers
  "leader decided for the owner". That is no owner approval, and the asker does not pass it on as one. The owner sees it
  at the next standup (at once if no standup runs); if the owner rejects it, work that builds on it stops at once.
- **The agent-architect stays on opus.** Do not pass another model when you call it; a hook blocks that.
  The owner wants its designs to come from deep reasoning on a model that is strong at it.
- **Scripts.** The python-developer writes the Python and Bash scripts and their tests; its file holds the rules for
  them ("Rules for scripts"). The kotlin-tech-lead reviews each change, and a change of `.claude/hooks/` or
  `scripts/gate.sh` also needs the approval of the traffic-simulation-expert. The linters and the test by the
  qa-engineer belong to a change of a script: an agent that only runs a script needs neither.
- **Security.** The skill `penetration-test` says how the two security roles work and what may be said in public about an
  open hole. Sessions create draft advisories; only the owner publishes or closes one. The push guard blocks the usual
  forms of the other writes in Bash. It does not see PowerShell or `curl`.
- **Changes to this file, the agent files and the skills `agent-design`, `dispatcher-run`, `customer-view`,
  `issue-election`, `llm-bugfix` and `gui-acceptance` (without its script, its test, and the positions in its
  section "Where things are")** are proposed by the agent-architect and approved by the traffic-simulation-expert. A
  change to the skill `penetration-test` is also proposed by the agent-architect, but approved by the
  cyber-security-leader.
- **Dispatcher and agent design** follows the `agent-design` skill: railway requirements first, at least
  three options, a spike per option, then a ladder of levels with pass marks, and an estimate that a
  second agent checks blind.

## Null safety in migrated code

The Java original had deliberate null safety. Java `X` without an annotation became Kotlin `X?`, and Java
`@NotNull X` became Kotlin `X`. Do not keep or add a null check that the Java code did not have. When
unsure, ask the java-senior-dev; the kotlin-tech-lead enforces this in review.
