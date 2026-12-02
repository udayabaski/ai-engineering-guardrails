#!/usr/bin/env python3
"""Run one Experiment B trial (DESIGN.md §4) and score it.

    python3 -I examples/experiment-b/run_trial.py CONDITION RUN_ID START_COMMIT OUT_DIR \\
        --model MODEL --budget-usd N

Uses the maintainer's Claude Code account and spends up to the budget: run only with their
go-ahead. Writes OUT_DIR/RUN_ID/: workspace/ (the agent's result), transcript.jsonl (stream-json),
session.json (what the session loaded), integrity.json and score.json.

Isolation: the agent works only in a fresh kit. The session loads project settings only (the kit's
own, which exist only in D), no MCP servers, and no session is saved. The start event of the
transcript records the tools, skills, agents and plugins actually loaded; integrity.json fails the
run if A or C loaded anything beyond the built-in tools, if D did not load the framework, or if
the transcript touches this repository, the hidden suite or the reference implementation.
Standard library only.
"""
import argparse
import json
import os
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]
FORBIDDEN = [str(REPO), "ReturnsAcceptanceTest", "reference.patch", "examples/experiment-b"]
TOOLS = "Bash,Read,Edit,Write,Glob,Grep,TodoWrite,Agent,Task,Skill,NotebookEdit"
# The maintainer chose (2026-12-01) to run trials without Claude Code's Bash sandbox: inside it Maven
# cannot write ~/.m2 or run the service's tests, the Maven-only exemption did not take effect, and
# agents could switch the sandbox off per command anyway (the discarded D2 did), which only adds
# noise. Every trial gets the same unsandboxed shell, in its own folder outside the repository.
SESSION_SETTINGS = json.dumps({"sandbox": {"enabled": False}})


def session_env() -> "dict[str, str]":
    """The environment every session gets: JAVA_HOME set to JDK 25, so Maven finds Java without the
    macOS /usr/bin/java stub (which cannot look the JDK up inside the sandbox) and without the agent
    having to discover it."""
    env = os.environ.copy()
    if not env.get("JAVA_HOME"):
        found = subprocess.run(["/usr/libexec/java_home", "-v", "25"], capture_output=True, text=True, check=False)
        if found.returncode != 0 or not found.stdout.strip():
            raise SystemExit("no JDK 25 found: set JAVA_HOME")
        env["JAVA_HOME"] = found.stdout.strip()
    env["PATH"] = env["JAVA_HOME"] + "/bin:" + env.get("PATH", "")
    return env


def session_info(transcript: Path) -> dict:
    """The first system/init event: what the session actually loaded."""
    for line in transcript.read_text(encoding="utf-8").splitlines():
        try:
            event = json.loads(line)
        except json.JSONDecodeError:
            continue
        if event.get("type") == "system" and event.get("subtype") == "init":
            return {k: event.get(k) for k in ("model", "tools", "skills", "agents", "plugins", "mcp_servers",
                                              "memory_paths", "slash_commands", "permissionMode", "cwd",
                                              "sandbox_enabled",
                                              "claude_code_version")}
    return {}


def integrity(condition: str, info: dict, transcript: Path, baseline_file: Path) -> dict:
    """A and C must load exactly the smoke test's baseline (Claude Code's built-ins); D the baseline
    plus the project's own agents and skills, and nothing else."""
    problems = []
    if not info:
        problems.append("no init event in the transcript")
    elif not baseline_file.is_file():
        problems.append(f"no baseline at {baseline_file}: run the smoke test (run_pilot.py) first")
    else:
        baseline = {k: set(v) for k, v in json.loads(baseline_file.read_text(encoding="utf-8")).items()}
        memory = info.get("memory_paths") or {}
        loaded = {
            "skills": set(info.get("skills") or []),
            "plugins": {p.get("source", p.get("name", "")) if isinstance(p, dict) else str(p)
                        for p in info.get("plugins") or []},
            "agents": set(info.get("agents") or []),
            "mcp_servers": {m.get("name", "") if isinstance(m, dict) else str(m) for m in info.get("mcp_servers") or []},
            "memory": {str(v) for k, v in memory.items() if k != "auto"},
        }
        cwd = str(info.get("cwd") or "")
        for key, values in loaded.items():
            extra = values - baseline.get(key, set())
            if condition in ("A", "C") and extra:
                problems.append(f"condition {condition} loaded {key} beyond the baseline: {sorted(extra)}")
            if condition == "D" and key in ("plugins", "mcp_servers") and extra:
                problems.append(f"condition D loaded {key} beyond the baseline: {sorted(extra)}")
            if condition == "D" and key == "memory" and any(not v.startswith(cwd) for v in extra):
                problems.append(f"condition D read instruction files outside the kit: {sorted(extra)}")
        if condition == "D" and not loaded["agents"] - baseline["agents"]:
            problems.append("condition D did not load the project's reviewer agents")
    text = transcript.read_text(encoding="utf-8")
    result = {}
    for line in reversed(text.splitlines()):
        try:
            event = json.loads(line)
        except json.JSONDecodeError:
            continue
        if event.get("type") == "result":
            result = event
            break
    if not result:
        problems.append("the session wrote no result: it did not finish")
    elif str(result.get("subtype", "")).startswith("error_max"):
        pass  # stopped at the spend (or turn) cap: a legitimate outcome, scored like any other
    elif result.get("is_error") or result.get("api_error"):
        problems.append(f"the session ended in an error: {result.get('api_error') or result.get('terminal_reason')}"
                        f" ({str(result.get('result', ''))[:120]})")
    touched = [needle for needle in FORBIDDEN if needle in text]
    if touched:
        problems.append(f"the transcript mentions {touched}")
    return {"ok": not problems, "problems": problems}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("condition", choices=["A", "C", "D"])
    parser.add_argument("run_id")
    parser.add_argument("start_commit")
    parser.add_argument("out_dir", type=Path)
    parser.add_argument("--model", required=True)
    parser.add_argument("--budget-usd", required=True)
    args = parser.parse_args()

    run = args.out_dir.resolve() / args.run_id
    if run.is_relative_to(REPO):
        raise SystemExit("OUT_DIR must be outside this repository: a trial must not be able to find it")
    if run.exists():
        raise SystemExit(f"{run} already exists")
    run.mkdir(parents=True)
    workspace = run / "workspace"
    subprocess.run([sys.executable, "-I", str(HERE / "make_kit.py"), args.condition, args.start_commit,
                    str(workspace)], check=True)
    prompt = (HERE / "prompt.txt").read_text(encoding="utf-8")
    transcript = run / "transcript.jsonl"
    cmd = ["claude", "-p", prompt, "--model", args.model, "--output-format", "stream-json", "--verbose",
           "--max-budget-usd", str(args.budget_usd), "--setting-sources", "project", "--strict-mcp-config",
           "--no-session-persistence", "--settings", SESSION_SETTINGS, "--permission-mode", "acceptEdits",
           "--allowedTools", TOOLS]
    started = time.monotonic()
    with transcript.open("w", encoding="utf-8") as out:
        result = subprocess.run(cmd, cwd=workspace, stdout=out, stderr=subprocess.STDOUT, env=session_env(),
                                check=False)
    elapsed = time.monotonic() - started
    info = session_info(transcript)
    info.update({"exit": result.returncode, "seconds": round(elapsed), "command": cmd[:2] + ["<prompt.txt>"] + cmd[3:]})
    (run / "session.json").write_text(json.dumps(info, indent=2) + "\n", encoding="utf-8")
    check = integrity(args.condition, info, transcript, args.out_dir.resolve() / "smoke" / "baseline.json")
    (run / "integrity.json").write_text(json.dumps(check, indent=2) + "\n", encoding="utf-8")
    with (run / "score.json").open("w", encoding="utf-8") as score:
        subprocess.run([sys.executable, "-I", str(HERE / "score_trial.py"), args.start_commit, str(workspace),
                        str(run / "scoring")], stdout=score, check=False)
    print(json.dumps({"run": args.run_id, "condition": args.condition, "integrity": check["ok"],
                      "seconds": round(elapsed)}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
