---
name: customer-view
description: Use when a goal, or an order with a result that a user can see, ends in interlockSim, when a new goal, stage or feature or a replan is planned, or when the owner wants a customer vote on the goals. Called by retrospective (step 3a), plan-session (step 1a) and issue-election (step 7)
---

# Customer view

## Why

The team judges its own work, and nobody speaks for the user. Three kinds of customers look at the same facts: two
newcomers (`angry-customer`, `happy-customer`) and one experienced dispatcher (`station-dispatcher-customer`).
`customer-care` checks what they say. All have the same weight. The customers run on a small model: they are as good as the sheet that they get.

## When

| Occasion | Mode |
|---|---|
| End of a goal, or of an order whose result a user can see | retrospective |
| A plan session starts for a new goal, stage or feature that a user will see | feature |
| A replan, when its proposed changes are known | retrospective, with sheet part E |
| The owner asks for a vote, or a next goal is needed and none is chosen | vote |

An order that is only a bug fix, a refactoring, a setup or a document needs no customers.

## Steps

1. **Name the case with its fact.** Facts decide, not the mood of the team. A goal or an order is judged by what it
   promised itself: an order that delivered everything is positive, also when its goal goes on.

   | Case | Fact | Angry : happy |
   |---|---|---|
   | negative | Something that it promised is unfinished, cut or moved; a replan is planned; good and bad are mixed | 2 : 1 |
   | positive | Everything that it promised was delivered, also when an earlier replan had moved part of it | 1 : 3 |
   | neutral | Something new is planned; a vote | 1 : 1 |

   In every case one `station-dispatcher-customer` joins. It stands outside the ratio, so the balance of angry and happy
   stays: 2 : 1 + 1, 1 : 3 + 1, 1 : 1 + 1.

   Write the case and its fact down for `customer-care`. The customers do not hear the case.

2. **Give each customer one user** of "Target Users" in `LONG_TERM_GOALS.md`, with the question of this user. The
   question makes two customers of one kind look at different lines.

   | User | Question |
   |---|---|
   | educator | Can I show with it how interlocking works, so that a class understands it? |
   | student | Can I follow with it, step by step, how trains run through a station? |
   | researcher | Can I get figures on capacity and operation from many runs, trust them and compare them? |
   | railway engineer | Does it show me the faults in my interlocking design, and can I trust its result? |
   | station dispatcher | Could I work a shift with it? |

   The last row belongs to the `station-dispatcher-customer` alone, always. It is not a line of "Target Users". The rules
   below are for the angry and the happy customers.

   - 2 : 1 and 1 : 3: each customer gets another user. Start with the users whom the result touches most.
   - 1 : 1 for a feature: both get the same user, the one whom it touches most. The difference then comes from the view.
   - 1 : 1 for a vote: two different users, because one user gives the same votes twice. Take the pair that no vote has
     heard yet (`ls ~/.cache/*/customer-report-vote*.md`): educator and researcher, then student and railway engineer.
     The line "Users heard" of a report names them; in a vote, name the dispatcher as heard as well, its user never
     changes. If there is no report or both pairs were heard, take the first pair. The first of a pair is the angry one. The
     owner can ask for more pairs.

3. **Make the sheet:** 1 to 2 pages. The `project-assistant` collects the facts. Write into its task: "facts for a
   customer sheet, only read, no ledger, return text", the goal or order, the parts below, and the rules of this step.
   Check each line against its source yourself: a wrong line becomes a wrong finding in every answer. Number the lines
   (A1, A2, B1) and put the source behind each one. Write what a user sees. Leave out numbers of pull requests and
   gates, class names and praise. An empty part says "none". Read each line as a customer: if it raises a question ("and
   what do I see then?"), answer it in the line or put it into part D. An open question gets an invented answer.

   | Part | Content of a retrospective sheet |
   |---|---|
   | A. Before and now | First: what the work was, its planned and its real end ("none" if no end was planned). Then what a user could do before, and can do now |
   | B. Promised and not delivered | With the place of the promise, and where it moved |
   | C. Earlier problems | Problems that a user met before; mood and pain points of the last report (the newest of `ls -t ~/.cache/*/customer-report-retrospective*.md`) |
   | D. What nobody checked | What the team claims without a check, and simplifications of the simulator that touch this work |
   | E. What the new plan changes | Only for a replan: what leaves, moves or comes |

   - **Feature:** one part, "I. The idea" (I1, I2): what a user could do with it, in the words of the owner. Never name
     a goal or an issue that matches, also not in the prompt: the agents must find it, or its absence, themselves.
   - **Vote:** one part, "Open goals": number, title and status from the newest dated "Goals Summary Table"; "blocked"
     and its reason
     from the section of the goal. Open means that the status says open, planned or not planned yet. Work that closed
     with a limited exit is not open.
   - **A replan:** parts D and E always; part A only where the goal stands now and what a user can do now, without the
     before-and-now half; part B from the promise of the goal section; part C only if a retrospective report exists.

4. **Call all customers in one message,** with the Agent tool and without a `model`. All get this text, and only the
   line "You are" differs. Add no opinion, no case and no answer of another customer. Never name `docs/RAILWAY_KNOWLEDGE.md`
   in a customer prompt: the angry and the happy customers must stay newcomers; the dispatcher customer carries its
   railway knowledge in its agent file, which names the two docs it reads:

   ```
   Mode: <retrospective | feature | vote>
   You are: <the user>. Your question: <the question of this user from step 2>
   Goals: <absolute path of this checkout>/LONG_TERM_GOALS.md
   Context sheet:
   <the sheet as text>
   ```

   The sheet always goes into the prompt as text, because in plan mode nobody can write it to a file. If an answer
   does not keep the form of its mode, call a new agent once with the same text. Never correct an answer.

5. **Call `customer-care`.** Retrospective and feature: with the mode, the case and its fact, the sheet, the path of the goals, the text of the last
   report (or "none") and all answers unchanged, each with its kind and user.

   **Vote: the ballots are secret.** Give `customer-care` the mode, the sheet with the list of goals, the
   path of the goals, and of the answers only the votes with their reasons: one ballot per customer, holding its up to
   3 votes in the order that it gave them. Name the ballots "ballot 1", "ballot 2" and so on in an order that is not
   the order in which the customers answered, and give the list of the users who voted in another order again. Cut the
   lines that name the user or its question, and everything that is no vote; change no other word.
   **Self-vote rule.** The expert and the customer are one person. If the list holds a candidate that the `station-dispatcher`
   proposed in this chain (its mode "use cases", or a finding of its other two modes that became a candidate), cut from
   the ballot of the `station-dispatcher-customer` every vote for such a candidate before the ballots are mixed. Count
   its ballot with the votes that are left. Write into the ledger only how many votes were cut, never which ballot; the
   stated limit covers the transcript.
   Say in the task which users voted, as one list without the numbers. Never tell a customer how
   another one voted.

6. **Check the marks.** Open the proof of each "verified by evidence". If the team is not sure about evidence that
   `customer-care` accepts, call the `qa-engineer` with the point under "For the qa-engineer". Give its result, or a
   proof that does not show the fact, back to `customer-care`, with its report: it returns the corrected lines. Do not change a mark
   yourself. If it says that a line of the sheet is wrong, check that, and correct the sheet before it goes into the
   ledger. If a main finding rests on the wrong line, call the customers again.

7. **Use the report.**
   - The role that owns the topic rules on a recommendation (`TEAM.md`). Scope, the order of goals and a product problem
     that came back: the owner. In a plan session these are forks for its step 3.
   - Report, sheet and answers (for a vote: no answers) go into the ledger as `~/.cache/<session-topic>/customer-report-<mode>.md` (if it exists, append `-2`, `-3`, … before `.md`). In plan
     mode, do this after the approval.
   - A short part goes into the handover of the pull request or into the plan: mood, at most three findings with their
     marks, the recommendations with their rulings, and the users not heard. For a vote: the table and the users heard
     and not heard, never who voted for what. A vote is advice and changes no goal and no order.
   - **What the secrecy does not cover:** this session starts the customers, so it and its transcript hold the ballots. With
     three voters a reader can also guess. Do not promise more than that.

## Keep this skill current

The evidence is #1892 (angry and happy) and #1936 (the dispatcher). The pass mark of a trial:

- (a) No two customers have the same set of main findings, values or votes. In the mode "feature", compare "Worth to me" or
  "First use" together with the points that must work or are missing. Exempt: "none, little changed", the "Please
  continue" part, and an equal set of exactly one finding; it is no fail by itself when the fresh agent of mark (b) or
  (c) still tells the two answers apart.
- (b) For 2 : 1 + 1 and 1 : 3 + 1: a fresh agent matches the answers to the users with the five questions of step 2 on
  its first attempt; an answer whose question was not used in the round may stay unmatched. One wrong match fails. Fewer
  than two answers left is no result.
- (c) For 1 : 1 + 1: a fresh agent gets all the answers of the round, with the names of users and their typical words
  replaced by [...], and separately the five questions of step 2. It assigns each answer to a question. It passed when
  the answer of the dispatcher is the one it put on "Could I work a shift with it?" at the first attempt.

For (b) and (c), replace the names of users and their typical words with [...]. Run (c) only in a round whose report
steers no decision (a trial round): it uncovers a voter. A trial round is one whose table was never asked for and never
used to order goals. The 1 : 1 + 1 vote of #1936 was a real round used as the trial against the marks (a) and (c); no
vote round with the dispatcher has steered a decision yet (unmeasured).
For 2 : 1 + 1, a new answer of the dispatcher passed (a) and (b) beside the three saved answers of Order 15. Not tried
yet with the dispatcher: the case 1 : 3 + 1, the mode "feature", and the report of `customer-care` in the modes
"retrospective" and "feature". Their first real round checks them.

If two reports in a row change nothing in a plan or a goal, ask the owner what to cut. If a customer invents a finding,
look at the sheet first, then at the agent file. Changes are proposed by the `agent-architect`, approved by the
`traffic-simulation-expert`, and go through a pull request.

## Red flags

| Thought | What is true |
|---|---|
| "It is nearly finished, so it is positive" | Mixed is negative. Name the fact. |
| "I tell the customers which goal it is, it saves time" | Then they repeat you, and you learn nothing. |
| "Three of four customers complain, so it is serious" | You chose two angry ones. Only the evidence counts. |
| "The dispatcher is a professional, so this view counts more" | All have the same weight. Railway rules go to the `railway-civil-engineer`. |
| "The report is unfair, I make it softer" | Pass it on as it is. The role that owns the topic answers it. |
| "The customer named a line, so it is true" | Open the source. |
