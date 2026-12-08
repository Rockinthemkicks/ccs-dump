"""Weekly manager review: Claude reads the week's reports, lessons and workflow docs, gives each agent
feedback, turns mistakes into clear lessons, retires stale ones, and proposes changes for the owner.

    python -m handbook.manager            # needs ANTHROPIC_API_KEY for the Claude review
    python -m handbook.manager --dry-run  # print what would be sent, change nothing

Without ANTHROPIC_API_KEY it still sends a plain weekly summary (counts, failures, open lessons).
The manager never edits the handbook, workflow docs or code itself: those changes are listed in
team_log/decisions.md as PROPOSED, and the owner decides.
"""
import argparse
import datetime as _dt
import json
import os
import re
import sys
import urllib.request

from . import kit

MODEL = os.environ.get("CLAUDE_MODEL", "claude-sonnet-5-5")
DAYS = int(os.environ.get("HANDBOOK_REVIEW_DAYS", "7"))


def _recent_reports(days=DAYS):
    cutoff = (kit._now() - _dt.timedelta(days=days)).strftime("%Y-%m-%d %H:%M")
    return [r for r in kit._read_jsonl(kit.REPORTS) if r.get("date", "") >= cutoff]


def _workflow_docs():
    d = kit.ROOT / "workflows"
    if not d.exists():
        return ""
    return "\n\n".join(f"### {p.name}\n{p.read_text(encoding='utf-8')[:2500]}" for p in sorted(d.glob("*.md")))


def _ask_claude(prompt, system):
    key = os.environ["ANTHROPIC_API_KEY"]
    body = json.dumps({"model": MODEL, "max_tokens": 3000, "system": system,
                       "messages": [{"role": "user", "content": prompt}]}).encode()
    req = urllib.request.Request("https://api.anthropic.com/v1/messages", data=body, method="POST", headers={
        "x-api-key": key, "anthropic-version": "2023-06-01", "content-type": "application/json"})
    with urllib.request.urlopen(req, timeout=180) as r:
        data = json.loads(r.read())
    text = "".join(b.get("text", "") for b in data.get("content", []))
    m = re.search(r"```(?:json)?\s*(.*?)```", text, re.S)
    text = m.group(1) if m else text
    return json.loads(text[text.find("{"): text.rfind("}") + 1])


SYSTEM = """You are Claude, the Manager of a small team of AI agents that work for the owner.
The owner (CEO) sets direction and decides. You review the team's week and help it improve.
Be concrete and brief. Base everything on the reports given; never invent results.
Reply with JSON only."""

PROMPT = """Here is this week's material for the project.

=== HANDBOOK ===
{handbook}

=== WORKFLOW DOCS ===
{workflows}

=== ACTIVE LESSONS (id: lesson) ===
{lessons}

=== REPORTS FROM THE LAST {days} DAYS ({n} reports) ===
{reports}

Return JSON with these keys:
{{
  "summary": "3-5 sentences for the owner: what the team did, what worked, what didn't",
  "feedback": [{{"agent": "name", "note": "one or two sentences of feedback for that agent"}}],
  "new_lessons": [{{"applies_to": "agent name or all", "lesson": "a clear, reusable rule learned from the reports or mistakes"}}],
  "retire_lessons": [{{"id": 0, "reason": "why it's covered, wrong or stale"}}],
  "proposed_changes": ["a change to the handbook, a workflow doc or code that needs the owner's OK"],
  "next_week": ["the most useful next steps"]
}}
Rules: turn raw 'mistake' lessons into clear rules (then retire the raw one); at most 5 new lessons;
never propose raising spending limits or skipping an approval step; empty lists are fine."""


def review(dry_run=False):
    reports = _recent_reports()
    lessons = kit.active_learnings()
    failed = [r for r in reports if r.get("status") != "ok"]
    agents = sorted({r["agent"] for r in reports})

    plain = [f"{len(reports)} reports from {', '.join(agents) or 'no agents'}; {len(failed)} needed attention.",
             f"{len(lessons)} active lessons."]

    result = None
    if os.environ.get("ANTHROPIC_API_KEY"):
        prompt = PROMPT.format(
            handbook=kit.HANDBOOK.read_text(encoding="utf-8")[:8000] if kit.HANDBOOK.exists() else "(none)",
            workflows=_workflow_docs()[:10000] or "(none)",
            lessons="\n".join(f"{l['id']}: [{l.get('kind', 'lesson')}] {l['lesson']}" for l in lessons) or "(none)",
            days=DAYS, n=len(reports),
            reports="\n\n".join(kit.format_report(r) for r in reports[-120:])[:30000] or "(no reports)")
        try:
            result = _ask_claude(prompt, SYSTEM)
        except Exception as e:
            plain.append(f"Claude review unavailable this week ({e.__class__.__name__}).")

    if dry_run:
        print(json.dumps(result, indent=2) if result else "\n".join(plain))
        return 0

    did = ["Weekly review of the team log"]
    findings, nxt = list(plain), []
    if result:
        findings = [result.get("summary", "")] + [f"{f['agent']}: {f['note']}" for f in result.get("feedback", [])]
        for l in result.get("new_lessons", [])[:5]:
            if kit.learn("Manager", l.get("lesson", ""), source="weekly review", applies_to=l.get("applies_to", "all")):
                did.append(f"New lesson: {l['lesson']}")
        for l in result.get("retire_lessons", []):
            try:
                kit.retire_learning(int(l["id"]), l.get("reason", ""))
                did.append(f"Retired lesson #{l['id']} ({l.get('reason', '')})")
            except Exception:
                pass
        proposals = [p for p in result.get("proposed_changes", []) if p]
        if proposals:
            with kit.DECISIONS.open("a", encoding="utf-8") as f:
                f.write(f"\n### {kit._stamp()} — proposed by the Manager (waiting for the owner)\n")
                f.writelines(f"- PROPOSED: {p}\n" for p in proposals)
            findings.append("Waiting for your OK (in decisions.md): " + " / ".join(proposals))
        nxt = result.get("next_week", [])
    kit.report("Manager", "weekly review", did=did, findings=findings, next=nxt,
               title="[Claude · Manager] Weekly standup")
    return 0


def main(argv=None):
    p = argparse.ArgumentParser()
    p.add_argument("--dry-run", action="store_true")
    a = p.parse_args(argv)
    return review(a.dry_run)


if __name__ == "__main__":
    sys.exit(main())
