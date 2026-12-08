# Agent Handbook — CCS Calendar Sync

Android app that turns the owner's CCS crew schedule screenshots into Google Calendar events.

This project runs like a small organization with AI agents as employees. This repo is our database for
everything. Communication: Pull requests, the GitHub Actions APK build + this team log. **Every agent reads this handbook before any work.**

Last updated 2026-12-07.

<!-- agent-context:start -->
## How we operate

1. **Every session starts here.** Read this handbook, the lessons in [TEAM_LOG.md](TEAM_LOG.md) and [decisions](team_log/decisions.md).
2. **Everything is saved in this repo.** Decisions, lessons and reports live in `handbook/`; the code is the product.
3. **Report back.** Every session ends with an I'm finished report (`python3 -m handbook.kit report ...`).
4. **Learn from mistakes.** Anything that cost time (a build error, a wrong assumption) becomes a lesson (`python3 -m handbook.kit learn ...`) so the next session doesn't repeat it.
5. **The owner decides.** Claude acts on her direction. Anything outside the limits below needs her OK.

## Hard limits (only the owner changes these)

- No accessibility access that interacts with CCS; read-only watcher only (owner decision).
- Never store or upload her schedule anywhere but her own calendar.
- No sync shortcut she has to tap every time.
- Claim a task in handbook/TASK_BACKLOG.md (put your name in Owner) before starting it; never take over or overwrite another agent's in-progress task or branch.
- Keep approved decisions and proposals apart: only APPROVED lines in decisions.md are rules. If instructions conflict, flag it in OPEN_QUESTIONS.md instead of picking one silently.
- After significant work, update CURRENT_STATE.md and AGENT_HANDOFF.md so the next agent (Claude, Claude Code, ChatGPT or any other) can pick up without asking.
- Never put API keys, tokens or passwords in a file, a log line, a report or a Telegram message.
- Never invent results, numbers, sources or quotes. If something is unknown, say so in the report.
- Never raise a spending limit, skip an approval step or publish/spend/list anything the owner hasn't approved.

## The team

- **Owner** — CEO and only user.
- **Claude · Developer** — Builds features in coding sessions; reports and logs lessons.
<!-- agent-context:end -->

## Project files (read these too)

| File | What it holds |
|---|---|
| [PROJECT_OVERVIEW.md](PROJECT_OVERVIEW.md) | Mission, strategy, editorial rules |
| [CURRENT_STATE.md](CURRENT_STATE.md) | What's done, what's live, what's in progress |
| [GOALS_AND_KPIS.md](GOALS_AND_KPIS.md) | What we measure |
| [TASK_BACKLOG.md](TASK_BACKLOG.md) | Tasks with owners (claim before you start) |
| [AGENT_HANDOFF.md](AGENT_HANDOFF.md) | Notes for whichever agent works next |
| [OPEN_QUESTIONS.md](OPEN_QUESTIONS.md) | Conflicts and questions for the owner |
| [team_log/decisions.md](team_log/decisions.md) | Decision log (APPROVED vs PROPOSED, with dates and reasons) |
| [TEAM_LOG.md](TEAM_LOG.md) | Activity log and changelog of agent runs |

This handbook is AI-agnostic: Claude, Claude Code, ChatGPT or any future agent works from these same files.
The portfolio-wide rules and the approval queue live in the owner's private `agent-hq` repo.

## Team log (the written record of everything)

- [TEAM_LOG.md](TEAM_LOG.md): lessons, recent problems and the latest reports, rebuilt automatically.
- `team_log/reports.jsonl`: every I'm finished report.
- `team_log/learnings.jsonl`: every lesson (active or retired), with who learned it and from what.
- [team_log/decisions.md](team_log/decisions.md): every change the owner approved, and changes waiting for her.

## Workflows (our playbook)

Every repeating process has its own doc in `handbook/workflows/`, listed in [00_INDEX.md](workflows/00_INDEX.md) with its status.
Each doc has: goal, who, schedule, steps, inputs and outputs, how we know it worked, and improvement notes.

- When the owner approves a change, Claude updates the workflow doc, adds a dated line under Improvement notes, and updates the index.
- New workflow? Once the owner confirms how it will run, Claude creates the next numbered doc and adds it to the index.

## The I'm finished report

```
[Agent] Finished — 2026-12-07 07:17 · Workflow 01
• Did: what was done
• Key findings: what matters
• Next: what happens next
• Blocked: nothing (or what's stuck and why)
```

Coding sessions write it with:

```
python3 -m handbook.kit report --agent Developer --workflow 01 --did "..." --finding "..." --next "..." --blocked "..."
```

## How the team learns

1. Every failed run is recorded as a **mistake** lesson automatically, and the next run sees it.
2. Agents add lessons with `[learn] ...` (or `python3 -m handbook.kit learn`).
3. When the owner asks, Claude reviews the week: feedback per agent, mistakes turned into clear rules, stale lessons retired, and changes that need the owner listed as PROPOSED in decisions.md.
4. The owner approves or rejects proposals; approved ones are written into the handbook or workflow docs.
