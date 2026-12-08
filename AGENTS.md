# ccs-dump — instructions for AI agents

## Agent Handbook (read first)

Every agent (Claude, Claude Code, ChatGPT, Codex or any other) reads `handbook/AGENT_HANDBOOK.md` before any work,
then `handbook/CURRENT_STATE.md`, `handbook/TASK_BACKLOG.md`, `handbook/AGENT_HANDOFF.md` and the lessons in
`handbook/TEAM_LOG.md`. Before finishing:
- write an I'm finished report: `python3 -m handbook.kit report --agent "<your role>" --workflow <nn> --did "..." --next "..." --blocked "..."`
- add anything learned the hard way: `python3 -m handbook.kit learn --agent "<your role>" "<lesson>"`
- update CURRENT_STATE.md and AGENT_HANDOFF.md; claim tasks in TASK_BACKLOG.md before starting them.
Only APPROVED lines in `handbook/team_log/decisions.md` are rules; put conflicts in `handbook/OPEN_QUESTIONS.md`.
