# Workflow 01: Coding session

**Goal:** Ship one small, tested change the owner asked for.

**Who:** Claude · Developer (any Claude Code session in this repo).

**Schedule:** Whenever the owner starts a session.

## Steps
1. Read this handbook, the lessons in TEAM_LOG.md and decisions.md.
2. Work on a branch; keep changes small.
3. Let the `build.yml` APK build pass.
4. Before finishing: `python3 -m handbook.kit report --agent Developer --workflow 01 --did ... --next ... --blocked ...`
5. Anything learned the hard way: `python3 -m handbook.kit learn --agent Developer "..."`.

## Inputs and outputs
In: owner's request. Out: PR + report + lessons.

## How we know it worked
Build passes; report written; owner merges.

## Improvement notes
- 2026-12-07: Workflow doc created with the Agent Handbook.
