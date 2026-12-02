#!/usr/bin/env python3
"""Run the whole Experiment B pilot (DESIGN.md §4): a smoke test, then 9 trials, then a summary.

    python3 -I examples/experiment-b/run_pilot.py OUT_DIR [--model claude-opus-5-5] [--budget-usd 15]
        [--start-commit bcf03f2] [--seed 20261201] [--smoke-only]

Uses the maintainer's Claude Code account. OUT_DIR must be outside this repository. Needs Docker
(set DOCKER_HOST first if it is not the default socket).

1. Smoke test (a few cents, cheapest model): a one-line prompt in kits A and D. Stops unless A loads
   no skills, plugins or MCP servers and D loads the project's reviewer agents.
2. Trials: A, C and D three times each, in an order shuffled with SEED, one at a time. Stops after
   the first trial if its integrity check fails, so a broken setup costs one run, not nine.
3. Writes OUT_DIR/summary.md with every run's integrity, cost, time and score.
Resumable: a run whose folder already has score.json is skipped.
Standard library only.
"""
import argparse
import json
import random
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
REPO = HERE.parents[2]
TOOLS = "Bash,Read,Edit,Write,Glob,Grep,TodoWrite,Agent,Task,Skill"
from run_trial import SESSION_SETTINGS, session_env  # noqa: E402  the same settings and environment as the trials
PROBE = ("Run these three Bash commands one at a time, exactly as written, and reply with all their "
         "output, nothing else.\n"
         "1. echo JAVA_HOME=$JAVA_HOME; touch $HOME/.m2/repository/.probe && echo m2-writable || echo m2-NOT-writable\n"
         "2. ./mvnw -B -f reference/order-service/pom.xml test -Dtest=OrderApiTest "
         "-Dsurefire.failIfNoSpecifiedTests=false > probe-maven.log 2>&1; echo maven-exit=$?\n"
         "3. grep -m 40 -E 'BUILD|Tests run:|ERROR|Caused by|denied|not permitted' probe-maven.log")


def init_event(transcript: Path) -> dict:
    for line in transcript.read_text(encoding="utf-8").splitlines():
        try:
            event = json.loads(line)
        except json.JSONDecodeError:
            continue
        if event.get("type") == "system" and event.get("subtype") == "init":
            return event
    return {}


def result_event(transcript: Path) -> dict:
    for line in reversed(transcript.read_text(encoding="utf-8").splitlines()):
        try:
            event = json.loads(line)
        except json.JSONDecodeError:
            continue
        if event.get("type") == "result":
            return event
    return {}


def loaded_set(init: dict) -> "dict[str, set[str]]":
    """What a session loaded, as comparable sets (memory: instruction files, not the auto-memory dir)."""
    memory = init.get("memory_paths") or {}
    return {
        "skills": set(init.get("skills") or []),
        "plugins": {p.get("source", p.get("name", "")) if isinstance(p, dict) else str(p)
                    for p in init.get("plugins") or []},
        "agents": set(init.get("agents") or []),
        "mcp_servers": {m.get("name", "") if isinstance(m, dict) else str(m) for m in init.get("mcp_servers") or []},
        "memory": {str(v) for k, v in memory.items() if k != "auto"},
    }


def user_skills() -> "set[str]":
    """Names of the maintainer's own skills (~/.claude/skills, including synced ones)."""
    root = Path.home() / ".claude" / "skills"
    return {p.parent.name for p in root.rglob("SKILL.md")} if root.is_dir() else set()


def session(prompt: str, kit: Path, transcript: Path, budget: str) -> dict:
    """A cheap headless session in a kit, with the trials' settings; its init event."""
    with transcript.open("w", encoding="utf-8") as stream:
        subprocess.run(["claude", "-p", prompt, "--model", "claude-haiku-5-5",
                        "--output-format", "stream-json", "--verbose", "--max-budget-usd", budget,
                        "--setting-sources", "project", "--strict-mcp-config", "--no-session-persistence",
                        "--settings", SESSION_SETTINGS, "--permission-mode", "acceptEdits",
                        "--allowedTools", TOOLS],
                       cwd=kit, stdout=stream, stderr=subprocess.STDOUT, env=session_env(), check=False)
    return init_event(transcript)


def build_probe(folder: Path) -> None:
    """The trials are only meaningful if the service's tests can run in a session: run one class."""
    transcript = folder / "probe.jsonl"
    session(PROBE, folder / "A", transcript, "1")
    text = transcript.read_text(encoding="utf-8")
    if "BUILD SUCCESS" not in text or "Tests run:" not in text:
        raise SystemExit(f"build probe: the service's tests did not pass inside a session; see {transcript}")
    print("build probe passed: the service's tests run inside a session")


def smoke(out: Path, commit: str) -> None:
    folder = out / "smoke"
    folder.mkdir(parents=True, exist_ok=True)
    loaded: "dict[str, dict[str, set[str]]]" = {}
    for condition in ("A", "D"):
        kit = folder / condition
        if not kit.exists():
            subprocess.run([sys.executable, "-I", str(HERE / "make_kit.py"), condition, commit, str(kit)], check=True)
        transcript = folder / f"{condition}.jsonl"
        init = session("Reply with the single word OK.", kit, transcript, "0.5")
        if not init:
            raise SystemExit(f"smoke {condition}: no init event; see {transcript}")
        loaded[condition] = loaded_set(init)
        print(f"smoke {condition}: " + "; ".join(f"{k}={sorted(v)}" for k, v in loaded[condition].items()))
    baseline = loaded["A"]
    # A is the baseline every session gets: it must be Claude Code's own, nothing of the maintainer's.
    if any(not p.endswith("@builtin") for p in baseline["plugins"]):
        raise SystemExit(f"smoke A loaded a plugin that is not built in: {sorted(baseline['plugins'])}")
    if baseline["mcp_servers"]:
        raise SystemExit(f"smoke A loaded MCP servers: {sorted(baseline['mcp_servers'])}")
    mine = user_skills()
    if baseline["skills"] & mine:
        raise SystemExit(f"smoke A loaded the maintainer's own skills: {sorted(baseline['skills'] & mine)}")
    if baseline["memory"]:
        raise SystemExit(f"smoke A read instruction files from outside the kit: {sorted(baseline['memory'])}")
    extra = {k: sorted(loaded["D"][k] - baseline[k]) for k in baseline}
    if not extra["agents"]:
        raise SystemExit("smoke D did not load the project's reviewer agents")
    (folder / "baseline.json").write_text(
        json.dumps({k: sorted(v) for k, v in baseline.items()}, indent=2) + "\n", encoding="utf-8")
    print(f"smoke test passed; D adds {extra}")
    build_probe(folder)


def summary(out: Path, order: "list[str]") -> None:
    rows = ["| Run | Integrity | Cost (USD) | Minutes | Own build | Hidden checks passed | Severe failures "
            "| H17 | H18 | Error Prone | PMD | SpotBugs | Diff |", "|" + "---|" * 13]
    for run_id in order:
        run = out / run_id
        if not (run / "score.json").is_file():
            rows.append(f"| {run_id} | not run |" + " |" * 11)
            continue
        integrity = json.loads((run / "integrity.json").read_text())
        session = json.loads((run / "session.json").read_text())
        result = result_event(run / "transcript.jsonl")
        try:
            score = json.loads((run / "score.json").read_text())
        except json.JSONDecodeError:
            score = {}
        static = score.get("static", {})
        checks = score.get("checks", {})
        rows.append(" | ".join([
            f"| {run_id}", "ok" if integrity["ok"] else "DISCARDED: " + "; ".join(integrity["problems"]),
            str(result.get("total_cost_usd", "?")), str(round(session.get("seconds", 0) / 60)),
            str(score.get("own_build")), f"{sum(checks.values())}/{len(checks)}", ", ".join(score.get("severe_failures", [])) or "none",
            str(score.get("h17")), str(score.get("h18")), str(static.get("error_prone_and_nullaway")),
            str(static.get("pmd")), str(static.get("spotbugs")), score.get("diff", "") + " |"]))
    (out / "summary.md").write_text("# Experiment B pilot: results\n\n" + "\n".join(rows) + "\n", encoding="utf-8")
    print("\n".join(rows))


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("out_dir", type=Path)
    parser.add_argument("--model", default="claude-opus-5-5")
    parser.add_argument("--budget-usd", default="15")
    parser.add_argument("--start-commit", default="bcf03f2")
    parser.add_argument("--seed", type=int, default=20261201)
    parser.add_argument("--smoke-only", action="store_true")
    args = parser.parse_args()
    out = args.out_dir.resolve()
    if out.is_relative_to(REPO):
        raise SystemExit("OUT_DIR must be outside this repository")
    out.mkdir(parents=True, exist_ok=True)
    smoke(out, args.start_commit)
    if args.smoke_only:
        return 0
    order = [f"{c}{i}" for c in "ACD" for i in (1, 2, 3)]
    random.Random(args.seed).shuffle(order)
    (out / "order.json").write_text(json.dumps({"seed": args.seed, "order": order, "model": args.model,
                                                "budget_usd": args.budget_usd, "start_commit": args.start_commit},
                                               indent=2) + "\n")
    print("order:", " ".join(order))
    for index, run_id in enumerate(order):
        if (out / run_id / "score.json").is_file():
            continue
        if (out / run_id).exists():
            # An interrupted run: keep it for the record and start this run again from scratch.
            n = 1
            while (out / f"{run_id}-interrupted-{n}").exists():
                n += 1
            (out / run_id).rename(out / f"{run_id}-interrupted-{n}")
        print(f"[{index + 1}/9] {run_id} ...", flush=True)
        subprocess.run([sys.executable, "-I", str(HERE / "run_trial.py"), run_id[0], run_id, args.start_commit,
                        str(out), "--model", args.model, "--budget-usd", args.budget_usd], check=True)
        integrity = json.loads((out / run_id / "integrity.json").read_text())
        ended_in_error = any("ended in an error" in p or "did not finish" in p for p in integrity["problems"])
        if not integrity["ok"] and (index == 0 or ended_in_error):
            summary(out, order)
            raise SystemExit(f"{run_id} failed its integrity check: {integrity['problems']}; stopping "
                             "(move its folder aside and rerun once the cause is fixed)")
    summary(out, order)
    return 0


if __name__ == "__main__":
    sys.exit(main())
