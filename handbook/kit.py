"""Agent Handbook kit: the team's shared rulebook, team log and "I'm finished" reports.

Standard library only, so it works in every repo without new dependencies.

What it does
------------
* context()  -> text every agent puts in front of its Claude prompts: the handbook's core rules plus the
               newest lessons from the team log, so agents keep learning from past runs and mistakes.
* report()   -> writes an "I'm finished" report (Did / Key findings / Next / Blocked) to the team log, the
               GitHub run summary, and Telegram (if TELEGRAM_BOT_TOKEN and TELEGRAM_CHAT_ID are set).
* learn()    -> adds a lesson to the team log (deduplicated).
* run CLI    -> wraps any command so every run is reported and every failure is logged as a mistake:

      python -m handbook.kit run --agent Scout --workflow 01 -- python -m agent.scout

  While the command runs, it can feed the report by printing lines that start with:
      [report] did: ...        [report] finding: ...     [report] next: ...
      [report] blocked: ...    [report] link: ...        [learn] a lesson worth keeping
  Runs that print no [report] lines and succeed are "idle"; with --quiet-if-idle they leave no trace
  (good for pollers that run every 30 minutes).

Files (all under handbook/):
    AGENT_HANDBOOK.md            the rulebook every agent reads first
    workflows/                   one numbered doc per repeating process + 00_INDEX.md
    team_log/reports.jsonl       every "I'm finished" report (machine-readable)
    team_log/learnings.jsonl     every lesson (machine-readable)
    team_log/decisions.md        changes the owner approved, and changes waiting for her
    TEAM_LOG.md                  the human-readable view, rebuilt after every write
"""
import argparse
import datetime as _dt
import json
import os
import re
import subprocess
import sys
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(os.environ.get("HANDBOOK_DIR") or Path(__file__).resolve().parent)
LOG_DIR = ROOT / "team_log"
REPORTS = LOG_DIR / "reports.jsonl"
LEARNINGS = LOG_DIR / "learnings.jsonl"
DECISIONS = LOG_DIR / "decisions.md"
HANDBOOK = ROOT / "AGENT_HANDBOOK.md"
TEAM_LOG_MD = ROOT / "TEAM_LOG.md"

MAX_REPORTS_KEPT = 400        # older reports are dropped from reports.jsonl (git history keeps them)
CONTEXT_LEARNINGS = 20        # newest active lessons put in front of prompts
CONTEXT_CHARS = 5000          # hard cap on context() size
TZ_NAME = os.environ.get("HANDBOOK_TZ", "America/Denver")


# ---------------------------------------------------------------- helpers
def _now():
    try:
        from zoneinfo import ZoneInfo
        return _dt.datetime.now(ZoneInfo(TZ_NAME))
    except Exception:
        return _dt.datetime.now().astimezone()


def _stamp():
    return _now().strftime("%Y-%m-%d %H:%M")


def _read_jsonl(path):
    if not path.exists():
        return []
    out = []
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line:
            try:
                out.append(json.loads(line))
            except json.JSONDecodeError:
                pass
    return out


def _write_jsonl(path, rows):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("".join(json.dumps(r, ensure_ascii=False) + "\n" for r in rows), encoding="utf-8")


def _append_jsonl(path, row):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a", encoding="utf-8") as f:
        f.write(json.dumps(row, ensure_ascii=False) + "\n")


def _norm(text):
    return re.sub(r"[^a-z0-9 ]", "", (text or "").lower()).strip()


def _as_list(x):
    if x is None:
        return []
    if isinstance(x, str):
        return [x] if x.strip() else []
    return [str(i) for i in x if str(i).strip()]


def _core_rules():
    """The part of the handbook between the agent-context markers (or the whole file if none)."""
    if not HANDBOOK.exists():
        return ""
    text = HANDBOOK.read_text(encoding="utf-8")
    m = re.search(r"<!-- agent-context:start -->(.*?)<!-- agent-context:end -->", text, re.S)
    return (m.group(1) if m else text).strip()


# ---------------------------------------------------------------- public API
def context(agent=None, max_learnings=CONTEXT_LEARNINGS):
    """Handbook rules + newest lessons, to put at the top of a system prompt. Never raises."""
    try:
        parts = []
        rules = _core_rules()
        if rules:
            parts.append("TEAM HANDBOOK (follow it):\n" + rules)
        lessons = active_learnings(agent)[-max_learnings:]
        if lessons:
            parts.append("LESSONS FROM PAST RUNS (apply them; newest last):\n" +
                         "\n".join(f"- {l['lesson']}" for l in lessons))
        text = "\n\n".join(parts)
        if len(text) > CONTEXT_CHARS:
            text = text[:CONTEXT_CHARS].rsplit("\n", 1)[0] + "\n(...)"
        return text + "\n\n" if text else ""
    except Exception:
        return ""


def with_context(system="", agent=None):
    """Return `system` with the handbook context in front of it."""
    ctx = context(agent)
    return (ctx + (system or "")).strip() if ctx else (system or "")


def active_learnings(agent=None):
    rows = [l for l in _read_jsonl(LEARNINGS) if l.get("status", "active") == "active"]
    if agent:
        rows = [l for l in rows if l.get("applies_to", "all") in ("all", agent)]
    return rows


def learn(agent, lesson, source="", applies_to="all", kind="lesson"):
    """Add a lesson to the team log. Returns False if it was already there."""
    lesson = (lesson or "").strip()
    if not lesson:
        return False
    rows = _read_jsonl(LEARNINGS)
    if any(_norm(r.get("lesson")) == _norm(lesson) for r in rows):
        return False
    next_id = max([int(r.get("id", 0)) for r in rows] + [0]) + 1
    _append_jsonl(LEARNINGS, {"id": next_id, "date": _stamp(), "agent": agent, "applies_to": applies_to,
                              "kind": kind, "lesson": lesson, "source": source, "status": "active"})
    rebuild_team_log()
    return True


def retire_learning(lesson_id, reason=""):
    rows = _read_jsonl(LEARNINGS)
    for r in rows:
        if int(r.get("id", 0)) == int(lesson_id):
            r["status"] = "retired"
            r["retired_reason"] = reason
    _write_jsonl(LEARNINGS, rows)
    rebuild_team_log()


def report(agent, workflow="", did=None, findings=None, next=None, blocked=None, links=None,
           status="ok", notify=True, title=None):
    """Record an "I'm finished" report. Never raises (a logging problem must not break a run)."""
    row = {"date": _stamp(), "agent": agent, "workflow": workflow, "status": status,
           "did": _as_list(did), "findings": _as_list(findings), "next": _as_list(next),
           "blocked": _as_list(blocked), "links": _as_list(links)}
    try:
        _append_jsonl(REPORTS, row)
        rows = _read_jsonl(REPORTS)
        if len(rows) > MAX_REPORTS_KEPT:
            _write_jsonl(REPORTS, rows[-MAX_REPORTS_KEPT:])
        rebuild_team_log()
    except Exception as e:
        print(f"[handbook] could not write team log: {e}", file=sys.stderr)
    text = format_report(row, title)
    _step_summary(text)
    if notify:
        telegram(text)
    return row


def format_report(row, title=None):
    head = title or f"[{row['agent']}] {'Finished' if row['status'] == 'ok' else 'NEEDS ATTENTION'}"
    wf = f" · Workflow {row['workflow']}" if row.get("workflow") else ""
    lines = [f"{head} — {row['date']}{wf}"]
    for label, key in (("Did", "did"), ("Key findings", "findings"), ("Next", "next"),
                       ("Blocked", "blocked"), ("Links", "links")):
        items = row.get(key) or []
        if key == "blocked" and not items:
            lines.append("• Blocked: nothing")
            continue
        if not items:
            continue
        if len(items) == 1:
            lines.append(f"• {label}: {items[0]}")
        else:
            lines.append(f"• {label}:")
            lines += [f"   – {i}" for i in items]
    return "\n".join(lines)


def telegram(text):
    """Send plain text to the owner's Telegram. Silent no-op without credentials or with HANDBOOK_TELEGRAM=0."""
    token = os.environ.get("TELEGRAM_BOT_TOKEN")
    chat = os.environ.get("TELEGRAM_CHAT_ID")
    if not token or not chat or os.environ.get("HANDBOOK_TELEGRAM", "1") == "0":
        return False
    prefix = os.environ.get("HANDBOOK_PROJECT", "")
    if prefix:
        text = f"{prefix}\n{text}"
    try:
        data = urllib.parse.urlencode({"chat_id": chat, "text": text[:4000],
                                       "disable_web_page_preview": "true"}).encode()
        urllib.request.urlopen(f"https://api.telegram.org/bot{token}/sendMessage", data=data, timeout=20)
        return True
    except Exception as e:
        print(f"[handbook] Telegram report not sent: {e.__class__.__name__}", file=sys.stderr)
        return False


def _step_summary(text):
    path = os.environ.get("GITHUB_STEP_SUMMARY")
    if path:
        try:
            with open(path, "a", encoding="utf-8") as f:
                f.write("\n```\n" + text + "\n```\n")
        except Exception:
            pass


def rebuild_team_log():
    """Rebuild handbook/TEAM_LOG.md, the human-readable view of the log."""
    reports = _read_jsonl(REPORTS)
    lessons = _read_jsonl(LEARNINGS)
    out = ["# Team Log", "",
           "Written by the agents; rebuilt after every report. Raw data: `team_log/reports.jsonl`, "
           "`team_log/learnings.jsonl`. Decisions: [`team_log/decisions.md`](team_log/decisions.md).", "",
           "## Lessons (active)", ""]
    active = [l for l in lessons if l.get("status", "active") == "active"]
    if active:
        out += [f"- **#{l['id']}** ({l['date'][:10]}, {l['agent']}"
                f"{'' if l.get('applies_to', 'all') == 'all' else ' → ' + l['applies_to']}): {l['lesson']}"
                for l in active]
    else:
        out.append("- None yet.")
    mistakes = [r for r in reports if r.get("status") != "ok"][-10:]
    out += ["", "## Recent problems", ""]
    out += [f"- {r['date']} **{r['agent']}** (workflow {r.get('workflow') or '-'}): "
            f"{'; '.join(r.get('blocked') or ['failed'])[:300]}" for r in reversed(mistakes)] or ["- None."]
    out += ["", "## Reports (newest first)", ""]
    for r in reversed(reports[-40:]):
        out += ["```", format_report(r), "```", ""]
    TEAM_LOG_MD.write_text("\n".join(out) + "\n", encoding="utf-8")


# ---------------------------------------------------------------- run wrapper
_TAG = re.compile(r"^\s*\[(report|learn)\]\s*(?:(did|finding|findings|next|blocked|link)\s*:)?\s*(.*)$", re.I)


def run_command(cmd, agent, workflow="", quiet_if_idle=False, tail_lines=15, notify="all"):
    """Run cmd, stream its output, collect [report]/[learn] lines, then report. Returns the exit code.

    notify: "all" (Telegram every non-idle report), "failures" (Telegram only when a run fails; for pollers
    that already message the owner about their work) or "none".
    """
    collected = {"did": [], "findings": [], "next": [], "blocked": [], "links": []}
    tail = []
    lessons = []
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, bufsize=1,
                            errors="replace", env={**os.environ, "PYTHONUNBUFFERED": "1"})
    for line in proc.stdout:
        sys.stdout.write(line)
        sys.stdout.flush()
        tail = (tail + [line.rstrip()])[-tail_lines:]
        m = _TAG.match(line)
        if not m:
            continue
        kind, field, value = m.group(1).lower(), (m.group(2) or "").lower(), m.group(3).strip()
        if kind == "learn":
            lessons.append(value)
            continue
        key = {"did": "did", "finding": "findings", "findings": "findings", "next": "next",
               "blocked": "blocked", "link": "links"}.get(field, "findings")
        if value:
            collected[key].append(value)
    code = proc.wait()
    for lesson in lessons:
        learn(agent, lesson, source=f"workflow {workflow} run {_stamp()}")
    if code != 0:
        err = [l for l in tail if l.strip()][-6:]
        collected["blocked"].append(f"Run failed (exit {code}). Last output: " + " | ".join(err)[:700])
        repeat = _same_failure_recently(agent, workflow, collected["blocked"][-1])
        _record_mistake(agent, workflow, err)
        run_url = _run_url()
        if run_url:
            collected["links"].append(run_url)
        report(agent, workflow, status="failed", notify=(notify != "none" and not repeat), **collected)
        return code
    idle = not any(collected.values()) and not lessons
    if idle and quiet_if_idle:
        return code
    if not collected["did"]:
        collected["did"].append("Run finished" + ("" if not idle else " — nothing new this time"))
    report(agent, workflow, status="ok", notify=(notify == "all" and not idle), **collected)
    return code


def _same_failure_recently(agent, workflow, blocked, hours=6):
    """True if the last report from this agent+workflow was the same failure within `hours` (no Telegram spam)."""
    cutoff = (_now() - _dt.timedelta(hours=hours)).strftime("%Y-%m-%d %H:%M")
    for r in reversed(_read_jsonl(REPORTS)):
        if r.get("agent") == agent and r.get("workflow") == workflow:
            return r.get("status") != "ok" and r.get("date", "") >= cutoff and blocked in (r.get("blocked") or [])
    return False


def _run_url():
    s, r, i = (os.environ.get(k) for k in ("GITHUB_SERVER_URL", "GITHUB_REPOSITORY", "GITHUB_RUN_ID"))
    return f"{s}/{r}/actions/runs/{i}" if s and r and i else ""


def _record_mistake(agent, workflow, err_lines):
    """Failures become 'mistake' entries the manager turns into lessons at the next review."""
    sig = " ".join(err_lines[-2:])[:300]
    if sig:
        learn(agent, f"Workflow {workflow or '?'} failed with: {sig}. Check this before repeating the step.",
              source="automatic, from a failed run", applies_to=agent, kind="mistake")


# ---------------------------------------------------------------- CLI
def main(argv=None):
    p = argparse.ArgumentParser(prog="python -m handbook.kit", description=__doc__.split("\n\n")[0])
    sub = p.add_subparsers(dest="cmd", required=True)

    r = sub.add_parser("run", help="run a command and report it")
    r.add_argument("--agent", required=True)
    r.add_argument("--workflow", default="")
    r.add_argument("--quiet-if-idle", action="store_true")
    r.add_argument("--notify", choices=["all", "failures", "none"], default="all")
    r.add_argument("command", nargs=argparse.REMAINDER)

    rep = sub.add_parser("report", help="write an I'm finished report")
    rep.add_argument("--agent", required=True)
    rep.add_argument("--workflow", default="")
    rep.add_argument("--status", default="ok")
    for f in ("did", "finding", "next", "blocked", "link"):
        rep.add_argument(f"--{f}", action="append", default=[])
    rep.add_argument("--no-notify", action="store_true")

    le = sub.add_parser("learn", help="add a lesson")
    le.add_argument("--agent", required=True)
    le.add_argument("--applies-to", default="all")
    le.add_argument("--source", default="")
    le.add_argument("lesson")

    ctx = sub.add_parser("context", help="print the prompt context")
    ctx.add_argument("--agent")

    sub.add_parser("rebuild", help="rebuild TEAM_LOG.md")

    a = p.parse_args(argv)
    if a.cmd == "run":
        cmd = a.command[1:] if a.command and a.command[0] == "--" else a.command
        if not cmd:
            p.error("give the command after --")
        return run_command(cmd, a.agent, a.workflow, a.quiet_if_idle, notify=a.notify)
    if a.cmd == "report":
        report(a.agent, a.workflow, did=a.did, findings=a.finding, next=a.next, blocked=a.blocked,
               links=a.link, status=a.status, notify=not a.no_notify)
    elif a.cmd == "learn":
        print("added" if learn(a.agent, a.lesson, a.source, a.applies_to) else "already known")
    elif a.cmd == "context":
        print(context(a.agent))
    elif a.cmd == "rebuild":
        rebuild_team_log()
    return 0


if __name__ == "__main__":
    sys.exit(main())
