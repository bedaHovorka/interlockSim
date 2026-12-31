---
name: issue-election
description: Use when the owner asks for an election, a vote or a ranked list of interlockSim issues by the team, for example which issue helps most for all open issues or for all goals, or the important backlog bugs or improvements, or when a replan is needed, for example because a previous order or wave left many bugs
---

# Issue election

## Why

"Which issue helps most" has no answer without defined effects and independent voters. The owner wants graded
effects, not opinions, and a list that shows why blocked issues are missing.

## Sets

- **X:** all open issues.
- **B:** the subset that the owner named, for example the Backlog milestone, bugs, issues without an open pull
  request, or improvements for named goals. Ask only if the request names none.
- A **bug** is behaviour that contradicts its own document, message or stated purpose. A label can be missing. A test
  that checks nothing and a document statement that is proven wrong count. A documented known limit, a structure rule,
  a refactoring and an unchecked claim do not.

## Steps

1. **Collect** (`project-assistant`, read only): all open issues with number, title, milestone, labels and body; native
   "blocked by" links (`gh api repos/{owner}/{repo}/issues/N/dependencies/blocked_by`); sub-issues
   (`.../issues/N/sub_issues`); open pull requests; and all comments of each issue in B, because owner rulings stand there.

2. **Filter B to non-blocked issues.** Apply, in this order: owner rulings in comments and notes, then native links,
   then the issue text. A newer ruling wins over an older text. Leave out: an open blocker, an open pull request, a
   waiting owner decision, a wait for an upstream fix or a trigger, parent issues, the ranked-list issue itself, and
   work in progress (a branch exists, or an approved plan names it). Write each
   left out issue with its reason. For bugs, the `kotlin-tech-lead` sorts which candidates are bugs.

3. **Make the data sheet.** Per candidate: number, title, milestone, labels, what it blocks, and 2 to 4 lines of what is
   wrong. Sort by issue number. Add the order of the goals, and the number and title of every open issue (X), so that H and G
   can be graded. Leave out old priorities and ranks. The sheet does not contain an issue that ranks the others
   (for example the priority list): it would lead their votes.

4. **Vote.** Call all voters in one message, each alone, with the same prompt, the sheet and this table. Voters:
   `traffic-simulation-expert`, `kotlin-tech-lead`, `agent-architect`, `railway-civil-engineer`, `qa-engineer`.
   An election is a decision, so the voters, one per role, run in parallel; sonnet suffices for a voter that this
   session has not started on opus yet. The `agent-architect` stays on opus, its hook blocks a passed model.
   Each voter returns one row per candidate, or "no view" for a candidate outside its field.
   Say in the prompt: "This is a vote. No study and no report form. Return only the table of grades, and under it the issue numbers behind each H."

   | Column | Meaning |
   |---|---|
   | H, helps other issues | Counts all open issues (X): 0 none, 1 one issue, 2 two or three, 3 four or more. Name the numbers after the table |
   | G, helps goals | 0 none, 1 a later goal (deeper in the owner's order of goals), 2 one of the next goals (the next in that order), 3 a next goal cannot finish without it |
   | S, safety or wrong result | 0 none, 1 misleading text alone, with no wrong output yet, 2 wrong result or false green check, 3 unsafe train movement |
   | U, a user sees it | 0 no, 1 in logs or files, 2 in the GUI or output, 3 stops or misleads the user's work |

   In H, the fix of the candidate makes another issue smaller, unblocked or unnecessary; touching the same file
   alone does not count. In U, a user is a user of the application (Target Users in `LONG_TERM_GOALS.md`). A fault
   that only the team sees is 0, or 1 when it is in logs or files.

   One person gives the cost C, so that it has one value: the `kotlin-tech-lead`, or the `traffic-simulation-expert`
   for `sim/`. 0 under 1 hour, 1 one pull request, 2 several pull requests, 3 an order.

5. **Count.**
   - Per column, take the median of the grades. Keep a half (1.5). An absent vote ("no view") is not the grade 0 ("none").
     Fewer than 3 grades: mark "few voices"; nothing is dropped and no value is substituted. No grade at all in the whole row: "Not ranked". No grade in a whole column: count it as 0 in the sum and mark the column "no view".
   - **Order:** sum of the medians of H, G, S and U. A tie: the lower C is first. Still a tie: the
     `traffic-simulation-expert` rules and writes the reason.
   - **Question 1,** "which helps all of X most": highest H. **Question 2,** "which helps all goals most": highest G.
     Name the winner of each, all of them on a tie.
     "Most important" means the order above.
   - In one column, if the highest and the lowest grade are 2 or more apart: open the source. The role that owns the topic rules (`TEAM.md`), and its grade
     replaces the median. Record the ruling with its source. Agreement is no evidence, most voters run on the same
     model. No second round.
   - The `railway-civil-engineer` can raise S, or add a safety condition with its source. It never removes an issue.

6. **Lists for goals.** Group by the owner's order of goals, rank inside each goal, and put Backlog issues that help
   these goals last.

7. **Customers, only when a list is about goals or the owner asks:** skill `customer-view`, mode "vote", which also
   calls `customer-care`. The candidates (number and title, sorted by number, without rank and grades) go in where the goals list goes in, and "issue" stands for "goal" in
   every output rule of that mode. The data sheet of the election is the context sheet of the call.
   Say in it that the list holds issues, and that a customer reads the lines of an issue there instead of a section of
   the goals file. Its
   secrecy rules hold here too: sums and neutral reasons, never who voted for what. The self-vote rule of `customer-view`
   (step 5) holds here, with "issue" for "goal": the caller cuts from the ballot of the `station-dispatcher-customer`
   every vote for an issue that a report of the `station-dispatcher` proposed in this chain. It is advice and changes no order.

8. **Report.** A table: rank, issue, H, G, S, U, C, one reason. Under it: "Not ranked, and why". Post it only where
   the owner named (a comment on an issue, or only in the answer). From the customer vote post only the table of
   `customer-care` with its lines on the users heard, the users not heard and the limits of the vote, never a ballot. The grades of the team in step 4 are not secret. Compare with an existing priority list after the
   count, and list the differences.

## Keep this skill current

Changes are proposed by the `agent-architect` and approved by the `traffic-simulation-expert`, through a pull
request. If two elections give the same list as the existing priority list, ask the owner if the election is still needed. A
grade that no voter uses gets a sharper definition.

## Red flags

| Thought | What is true |
|---|---|
| "I rank them myself, it is faster" | The owner asked for an election. One view is not a vote. |
| "I give the voters the old list, it saves time" | Then they repeat it. |
| "Four voters agree, so it is certain" | They can share a model. Open the source. |
| "A blocked issue is important, so I put it in" | It goes into "Not ranked", with the reason. |
| "A voter left it out, so it counts as 0" | An absent vote is not the grade 0 ("none") and is not substituted; only a column with no grade at all counts 0 in the sum, marked "no view". |
