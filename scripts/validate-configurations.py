#!/usr/bin/env python3
"""Repository-wide configuration checks that no single project's tests can see.

  1. Every required check in a ruleset names a job of a workflow that runs on pull requests in the
     same scope (a renamed job, or a job of a reusable workflow, which reports as "Caller / job",
     would leave the ruleset waiting forever for a check that never reports).
  2. Every third-party action is pinned to a full commit SHA.
  3. Every workflow declares top-level permissions (least privilege, not the repository default).
  4. Each stack's schema copies match shared-engineering-policies/schemas/.
  5. The Engineering Guardrails Gate job needs every other job of its workflow, so no workflow can be
     left out of the single required check. It runs with if: always(), and its jq filter, evaluated
     against fixtures, passes only when every needed job succeeded (review may be skipped outside
     pull requests): a failed, cancelled or skipped job, or no jobs at all, must fail it.
  6. Every path the Java registry protects for CODEOWNERS is owned in the repository's root CODEOWNERS
     (gitignore-style matching on whole path segments; the last matching line wins).
     The gate step itself cannot be neutralised: one step, no continue-on-error, RESULTS taken from
     toJSON(needs), and nothing after the jq command.
  7. Nothing runs outside the gate: ci.yml is the only workflow triggered by push or pull_request, and
     every reusable workflow is called from it. A workflow's on: must be a block mapping, so its
     events can be read.
  8. Review workflows read maintainer approvals when the job runs, never labels from the event;
     an approval counts only from someone with admin or maintain permission who is not the pull
     request author, in a comment nobody edited (labels in the event payload are frozen: a re-run
     reuses the payload, so an approval given after the run would have no effect).
     The gate's job decides from reports another job produced (review.sh gate --evidence-dir) and
     never runs the cited tests itself, since they execute the pull request's code.
  10. A job whose verdict judges the pull request without testing its code (review gate, risk policy,
     SBOM scan, CodeQL) restores no cache: jobs that run pull request code can save one.
  9. No build output (a target/ directory) is committed anywhere.
  12. Every run: script parses (bash -n, with ${{ }} expressions replaced), and a line that
     continues a command (starts with --option) follows a line ending in a single backslash: a
     doubled backslash is valid shell that silently splits the command in two.
  11. The independent AI review job (review.sh ai-review) holds the model key, so it runs no pull
     request code: it checks out the base commit, runs that harness (working-directory trusted...)
     against the pull request's project (--project), restores no cache and has no write permission.
     No other job reads the AI_REVIEW_API_KEY secret (ci.yml may only pass it to review.yml in a
     secrets: block), no job exposes every secret, and comments never satisfy these checks. The job
     itself is pinned by digest (AI_REVIEW_JOB_SHA256): any edit needs a reviewed digest update.
  13. Only the Risk tier job (review.sh pr-status) may write to a pull request (pull-requests or
     issues: write), and it runs no pull request code: the base commit's harness reads the pull
     request's checkout as data (--project), with no cache, no token left in a checkout, no other
     write permission and no model key. ci.yml may grant the permission only to its call of review.yml,
     and that call no more than contents: read and pull-requests: write. Every permissions block is plain
     `scope: read|write|none` lines, and outside block scalars every workflow line is a plain unquoted
     `key: value` or `- item` with no tag, anchor, alias, flow mapping, tab or one-line job, so these
     line checks see every job and every grant. The job never fails the check: it and every step
     continue on error, and every step has its own time limit inside the job's (a job that hits its
     own limit is cancelled, which fails the review.yml call). The job is pinned by digest
     (RISK_TIER_JOB_SHA256), like rule 11's.

Usage: python3 -I scripts/validate-configurations.py      (exit 1 and a list of problems on failure)
Standard library only: workflows are read with line patterns, not a YAML parser.
"""
import hashlib
import json
import re
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
# (rulesets directory, workflows directory): the monorepo, and the Java template used standalone.
SCOPES = [(".github/rulesets", ".github/workflows"),
          ("java-spring-boot/.github/rulesets", "java-spring-boot/.github/workflows")]
SCHEMA_COPIES = {"java-spring-boot/docs": ["guardrails.schema.json", "review-result.schema.json"]}
JOB = re.compile(r"^  ([A-Za-z0-9_-]+):\s*$")
NAME = re.compile(r"^    name:\s*(.+?)\s*$")
USES = re.compile(r"^\s*-?\s*uses:\s*([^\s#]+)")


def triggers(text: str) -> "set[str] | None":
    """Events in a workflow's on: block, or None when on: is not a block mapping (on: push,
    on: [push, pull_request]): those forms are rejected rather than parsed."""
    block = re.search(r"(?ms)^on:[ \t]*(?:#.*)?\n(.*?)(?=^\S)", text + "\nend:")
    if not block:
        return None
    return set(re.findall(r"(?m)^  ([a-z_]+):", block.group(1)))


def job_blocks(text: str) -> "dict[str, str]":
    """Job id -> the job's lines, from the jobs: section."""
    jobs_section = re.search(r"(?ms)^jobs:\n(.*?)(?=^\S|\Z)", text)
    if not jobs_section:
        return {}
    return dict(re.findall(r"(?ms)^  ([A-Za-z0-9_-]+):\n(.*?)(?=^  [A-Za-z0-9_-]+:\n|\Z)", jobs_section.group(1)))


def job_names(workflow: Path) -> set[str]:
    """Check names a workflow reports: each job's name, or its id when it has none. A job that calls a
    reusable workflow (uses:) reports only as "Caller / job", so its own name is not a check."""
    names = set()
    for job, body in job_blocks(workflow.read_text(encoding="utf-8")).items():
        if re.search(r"(?m)^    uses:", body):
            continue
        name = re.search(r"(?m)^    name:\s*(.+?)\s*$", body)
        names.add(name.group(1).strip("'\"") if name else job)
    return names


def gate_needs(workflow: Path) -> "tuple[set[str], set[str], str] | None":
    """(other job ids, the gate's needs, the gate's body) for a workflow with an Engineering Guardrails
    Gate, else None."""
    blocks = job_blocks(workflow.read_text(encoding="utf-8"))
    gate = next((job for job, body in blocks.items()
                 if re.search(r"(?m)^    name:\s*Engineering Guardrails Gate\s*$", body)), None)
    if gate is None:
        return None
    body = blocks[gate]
    inline = re.search(r"(?m)^    needs:\s*\[(.*)\]", body)
    listed = ({n.strip() for n in inline.group(1).split(",")} if inline
              else set(re.findall(r"(?m)^      - ([A-Za-z0-9_-]+)\s*$", body)))
    return set(blocks) - {gate}, listed, body


def gate_problems(body: str, needs: "set[str]") -> "list[str]":
    """The gate must run with if: always(), and its jq filter must fail closed (fixtures below)."""
    problems = []
    if not re.search(r"(?m)^    if:\s*always\(\)\s*$", body):
        problems.append("the gate does not run with if: always(), so a failed dependency would skip it")
    if "continue-on-error" in body:
        problems.append("the gate uses continue-on-error, so a failing filter would still pass")
    steps = body.split("\n    steps:\n", 1)[1] if "\n    steps:\n" in body else ""
    if len(re.findall(r"(?m)^      - ", steps)) != 1:
        problems.append("the gate must have exactly one step (a later step could report success)")
    if not re.search(r"(?m)^          RESULTS: \$\{\{ toJSON\(needs\) \}\}\s*$", body):
        problems.append("the gate's RESULTS must be ${{ toJSON(needs) }}")
    program = re.search(r"jq -e --arg event \"\$EVENT\" '(.*?)'(.*)", body, re.S)
    if not program:
        return problems + ["the gate's jq filter (jq -e --arg event \"$EVENT\" '...') was not found"]
    if program.group(2).strip():
        problems.append("the gate runs something after its jq filter (|| true, a later command), so the "
                        "filter's exit status is not the step's")
    run_start = body.find("run: |")
    if run_start < 0 or re.search(r"\bexit\b|set \+e|\|\||;\s*true\b", body[run_start:program.start()]):
        problems.append("the gate's run script can end before its filter or mask failures (exit, set +e, ||, ; true)")
    keys = set(re.findall(r"(?m)^      (?:- |  )([A-Za-z_-]+):", steps))
    if extra := keys - {"name", "env", "run"}:
        problems.append(f"the gate's step may only have name, env and run, not {', '.join(sorted(extra))} "
                        "(an if:, shell: or uses: could skip or replace the filter while the job passes)")
    jq = shutil.which("jq")
    if not jq:
        return problems + ["jq is not installed, so the gate's filter could not be evaluated"]
    others = sorted(needs - {"review"}) or ["build"]
    ok = {n: {"result": "success"} for n in others}
    cases = [("all succeeded", {**ok, "review": {"result": "success"}}, "pull_request", True),
             ("no jobs", {}, "pull_request", False),
             ("review skipped on push", {**ok, "review": {"result": "skipped"}}, "push", True),
             ("review skipped on a pull request", {**ok, "review": {"result": "skipped"}}, "pull_request", False),
             # A submitted or dismissed review runs the checks again: the Risk policy must run then too.
             ("review skipped on a review", {**ok, "review": {"result": "skipped"}}, "pull_request_review", False),
             ("review skipped in the merge queue", {**ok, "review": {"result": "skipped"}}, "merge_group", True)]
    for job in others + ["review"]:
        for outcome in ("failure", "cancelled", "skipped"):
            if job == "review" and outcome == "skipped":
                continue
            for event in ("pull_request", "pull_request_review", "merge_group", "push"):
                cases.append((f"{job} {outcome}", {**ok, "review": {"result": "success"}, job: {"result": outcome}},
                              event, False))
    for label, results, event, expected in cases:
        run = subprocess.run([jq, "-e", "--arg", "event", event, program.group(1)], input=json.dumps(results),
                             capture_output=True, text=True, check=False)
        if (run.returncode == 0) != expected:
            problems.append(f"the gate's jq filter {'fails' if expected else 'passes'} when {label} ({event})")
    return problems


def matches(pattern: str, path: str) -> bool:
    """CODEOWNERS (gitignore-style) matching on whole path segments."""
    directory = pattern.endswith("/")
    body = pattern.rstrip("/")
    if body.startswith("**/"):
        prefix, body = "(?:.*/)?", body[3:]
    elif body.startswith("/") or "/" in body:
        prefix, body = "", body.lstrip("/")
    else:
        prefix = "(?:.*/)?"
    regex = (re.escape(body).replace(r"\*\*", ".*").replace(r"\*", "[^/]*").replace(r"\?", "[^/]"))
    return re.fullmatch(prefix + regex + ("/.*" if directory else "(?:/.*)?"), path) is not None


def owned(codeowners: "list[tuple[str, list[str]]]", path: str) -> bool:
    """True if the last CODEOWNERS line that matches the path names at least one owner."""
    result = False
    for pattern, owners in codeowners:
        if matches(pattern, path):
            result = bool(owners)
    return result


def codeowners_entries(text: str) -> "list[tuple[str, list[str]]]":
    entries = []
    for line in text.splitlines():
        line = line.split(" #", 1)[0].strip()
        if line and not line.startswith("#"):
            pattern, *owners = line.split()
            entries.append((pattern, owners))
    return entries


# Jobs whose verdict judges the pull request without testing its code: they must not run anything a
# pull request job could have written (the Maven cache).
VERDICT_MARKERS = ("review.sh gate", "review.sh policy", "review.sh ai-review", "trivy", "github/codeql-action")


def without_comments(text: str) -> str:
    """Workflow text without comment lines or trailing comments, so a comment cannot satisfy a rule."""
    lines = []
    for line in text.splitlines():
        if line.lstrip().startswith("#"):
            continue
        lines.append(re.sub(r"\s+#.*$", "", line))
    return "\n".join(lines)


def steps(job: str) -> "list[str]":
    """Each step of a job, starting at its '- ' line."""
    return re.split(r"(?m)^      - ", without_comments(job))[1:]


MVNW = re.compile(r"(?<![\w-])mvnw\b")
FETCH_MAVEN = "tools/fetch-maven.sh"


FETCH_STEP = re.compile(r"(?m)^\s*run: tools/fetch-maven\.sh\s*$")
SKIPPABLE = re.compile(r"(?m)^\s*(?:-\s+)?(?:if|continue-on-error):")


def maven_fetch_problems(job: str) -> "list[str]":
    """A verdict job builds without a cache, so it must install Maven with retries before it runs it:
    a step whose run is exactly the script, which cannot be skipped or have its failure ignored."""
    fetched = False
    for step in steps(job):
        if MVNW.search(step) and not fetched:
            return [f"runs mvnw without a cache before a step that runs only {FETCH_MAVEN}, with no if: or "
                    "continue-on-error: (one failed download of Maven would fail the check)"]
        if FETCH_STEP.search(step) and not SKIPPABLE.search(step):
            fetched = True
    return []


def review_script_problems(text: str) -> "list[str]":
    """review.sh builds the harness in uncached CI jobs: the line right before its first mvnw must be
    the script, unconditionally."""
    lines = [line.strip() for line in text.splitlines() if line.strip() and not line.strip().startswith("#")]
    first = next((i for i, line in enumerate(lines) if MVNW.search(line)), None)
    if first is not None and (first == 0 or lines[first - 1] != FETCH_MAVEN):
        return [f"runs mvnw without {FETCH_MAVEN} on the line before it (the CI jobs that build the "
                "harness have no Maven cache)"]
    return []


# Platform workflows (java-spring-boot/docs/platform-workflows.md): called from another repository, a
# job takes the harness from this repository at the commit the caller pinned. That checkout is the
# trust anchor, so it is written one way only. Whether the caller is this repository is decided by
# its literal name, never by job.* contexts alone: if GitHub filled job.workflow_repository with the
# caller, the checkout below would fail instead of quietly running the caller's own harness.
FRAMEWORK_REPOSITORY = "udayabaski/ai-engineering-guardrails"
HARNESS_CHECKOUT = (
    f"        if: github.repository != '{FRAMEWORK_REPOSITORY}'",
    "          persist-credentials: false",
    f"          repository: {FRAMEWORK_REPOSITORY}",
    f"          ref: ${{{{ job.workflow_repository == '{FRAMEWORK_REPOSITORY}' && job.workflow_sha || 'unexpected-job-workflow' }}}}",
    "          path: harness",
)
# The consolidated report's script: the base commit here, the pinned commit from another repository.
REPORT_CHECKOUT = (
    "          persist-credentials: false",
    f"          repository: {FRAMEWORK_REPOSITORY}",
    f"          ref: ${{{{ github.repository == '{FRAMEWORK_REPOSITORY}' && (github.event.pull_request.base.sha || github.sha)"
    f" || (job.workflow_repository == '{FRAMEWORK_REPOSITORY}' && job.workflow_sha || 'unexpected-job-workflow') }}}}",
    "          sparse-checkout: java-spring-boot/tools/review",
)
HARNESS_ENV = re.compile(r"(?m)^\s+HARNESS:\s*(.*)$")
HARNESS_VALUES = {
    f"${{{{ github.repository == '{FRAMEWORK_REPOSITORY}' && '{checkout}/java-spring-boot' || 'harness/java-spring-boot' }}}}"
    for checkout in ("project", "trusted")
}
CHECKOUT_PATH = re.compile(r"(?m)^\s+path:\s*(.*?)\s*$")


def checkout_path(step: str) -> str:
    """A checkout's path as the runner resolves it: quotes, ./ and trailing slashes do not matter."""
    m = CHECKOUT_PATH.search(step)
    path = m.group(1).strip("'\"") if m else ""
    while path.startswith("./"):
        path = path[2:]
    return path.rstrip("/")


def harness_problems(text: str) -> "list[str]":
    """A checkout into harness/ is exactly HARNESS_CHECKOUT, no other checkout names this repository
    or job.workflow_*, and HARNESS names only the caller's own checkout (when this repository is the
    caller) or that one."""
    problems = []
    for st in steps(text):
        lines = {line.rstrip() for line in st.splitlines()}
        if "actions/checkout@" not in st:
            if checkout_path(st) == "harness":
                problems.append("writes into harness/ with a step that is not the harness checkout")
            continue
        if checkout_path(st) == "harness":
            missing = [line.strip() for line in HARNESS_CHECKOUT if line not in lines]
            if missing:
                problems.append("checks out harness/ other than at the caller-pinned commit of this repository "
                                f"(needs: {'; '.join(missing)})")
        elif FRAMEWORK_REPOSITORY in st or "job.workflow_" in st:
            if checkout_path(st) or any(line not in lines for line in REPORT_CHECKOUT):
                problems.append(f"checks out this repository or job.workflow_* into {checkout_path(st) or 'the workspace'}; "
                                "only the harness/ checkout and the report's may")
    for value in HARNESS_ENV.findall(without_comments(text)):
        if value.strip() not in HARNESS_VALUES:
            problems.append(f"sets HARNESS to something other than this repository's harness: {value.strip()[:80]}")
    return problems


# The other jobs that run the harness (or the report script) from another repository, pinned by
# content like the AI review and Risk tier jobs: pattern checks cannot foresee every way to point a
# job at the caller's own copy (a PATH or HARNESS reassigned in a script, a direct call), so any edit
# needs a reviewed digest update.
PLATFORM_JOB_SHA256 = {
    (".github/workflows/review.yml", "evidence"): "ee6b4bc5c2c35a0f733acc6d38e688f50d65f608182336a8da48474fa3bd6645",
    (".github/workflows/review.yml", "review"): "e513fe41534de53bfe75f7e6322dc55177fd4c0ae341cea172c3010b707d5ed1",
    (".github/workflows/review.yml", "policy"): "3beac669ecf5a2a0ab34134d8ca039915e2e0b4321b0f7aff369ee7091c8dbd2",
    (".github/workflows/report.yml", "report"): "faebca0eb29e372dde8d1c6697e4186fa2a211579fa86c06e1e84727cb7b791a",
}


def platform_job_problems(rel: str, text: str) -> "list[str]":
    problems = []
    jobs = {(re.match(r"[\w-]+", job) or [""])[0]: job for job in workflow_jobs(text)}
    for (path, job_id), pinned in PLATFORM_JOB_SHA256.items():
        if path != rel:
            continue
        job = jobs.get(job_id)
        if job is None:
            problems.append(f"job {job_id} is missing; it runs this repository's harness for other repositories")
        elif job_digest(job) != pinned:
            problems.append(f"job {job_id} changed; it runs this repository's harness for other repositories, so "
                            f"review the change, then set its entry in PLATFORM_JOB_SHA256 to {job_digest(job)}")
    return problems


def schedule_input_problems(text: str, events: "set[str]") -> "list[str]":
    """A scheduled run has no inputs: in a workflow that also runs on a schedule, every inputs.x
    needs a fallback (inputs.x || 'default'), or the scheduled scan breaks unnoticed."""
    if "schedule" not in events:
        return []
    bare = [m.group(1) for m in re.finditer(r"\binputs\.([\w-]+)(?![\w-])(?!\s*\|\|)", without_comments(text))]
    return [f"uses inputs.{name} without a fallback, but a scheduled run has no inputs" for name in sorted(set(bare))]


# A caller's project-path ends up in working directories, artifact paths and SARIF paths. Every job
# that reads it (inputs.project-path, in any letter case or bracket form) first checks it is a plain
# relative path inside the checkout (no '..', no absolute path, no segment starting with a dot), with
# this exact test on a PROJECT variable set from it. In a job not pinned by digest, that check is the
# job's first step, which cannot be skipped, and a step that runs after a failure (always(),
# failure(), cancelled()) runs only if the check passed: the job's default working directory is the
# unchecked path too.
PROJECT_PATH_CHECK = '[[ "$PROJECT" =~ ^(\\.|[A-Za-z0-9_-][A-Za-z0-9._-]*(/[A-Za-z0-9_-][A-Za-z0-9._-]*)*)$ ]]'
# The check runs as a step's whole run line, or opens a line that stops on a mismatch.
PROJECT_PATH_RUN = re.compile(r"(?m)^\s+run: '" + re.escape(PROJECT_PATH_CHECK) + r"'\s*$"
                              r"|^\s+" + re.escape(PROJECT_PATH_CHECK) + r" \|\| \{ echo [^\n]*; exit 1; \}\s*$")
PROJECT_FROM_INPUT = re.compile(r"(?m)^\s+PROJECT: \$\{\{ inputs\.project-path(?: \|\| '[\w./-]+')? \}\}\s*$")
READS_PROJECT_PATH = re.compile(r"""inputs\s*(?:\.\s*project-path\b|\[\s*['"]project-path['"]\s*\])""", re.I)
# A condition with any status function gets no implicit success() &&, so it may run after the check
# failed (success() == false, !(success()), always() ...), unless a top-level && term requires
# success() or the check itself. GitHub's expression functions ignore letter case.
STATUS_FUNCTION = re.compile(r"\b(?:always|failure|cancelled|success)\s*\(", re.I)
BARE_SUCCESS = re.compile(r"success\s*\(\s*\)", re.I)
CHECK_PASSED = "steps.project-path.outcome == 'success'"
# An if: is one expression, or one ${{ }} around the whole value. Literal text beside a ${{ }} makes
# it an interpolated string, which is always true, whatever its terms say.
WHOLE_EXPRESSION = re.compile(r"\$\{\{(?:(?!\$\{\{|\}\}).)*\}\}", re.S)


def top_level_terms(condition: str) -> "list[str]":
    """The &&-joined terms of a condition outside parentheses (its ${{ }} removed); none when it has
    a top-level ||, which could make the whole condition true without any one term."""
    text = condition.strip()
    if text.startswith("${{") and text.endswith("}}"):
        text = text[3:-2].strip()
    terms, depth, start, i = [], 0, 0, 0
    while i < len(text):
        c = text[i]
        if c in "'\"":
            end = text.find(c, i + 1)
            i = len(text) if end < 0 else end + 1
            continue
        if c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
        elif depth == 0 and text.startswith("||", i):
            return []
        elif depth == 0 and text.startswith("&&", i):
            terms.append(text[start:i].strip())
            start = i + 2
            i += 2
            continue
        i += 1
    terms.append(text[start:].strip())
    return terms


def step_condition(step: str) -> str:
    """A step's if: value (a step from steps(): its keys are on its first line or at the step's key
    column), with a block scalar's lines joined and whitespace collapsed. A block scalar without the
    strip indicator (if: | or if: >) keeps its final newline, as GitHub receives it."""
    lines = step.splitlines()
    # The step's keys sit where its first key does: eight spaces, plus any extra after the '- '.
    col = 8 + len(lines[0]) - len(lines[0].lstrip(" ")) if lines else 8
    for i, line in enumerate(lines):
        own_key = i == 0 or (line.startswith(" " * col) and not line.startswith(" " * (col + 1)))
        m = re.match(r"^\s*if:\s*(.*)$", line) if own_key else None
        if not m:
            continue
        value = m.group(1).strip()
        newline = ""
        if value[:1] in ("|", ">"):
            newline = "" if "-" in value else "\n"
            block = []
            for rest in lines[i + 1:]:
                if rest.strip() and not rest.startswith(" " * (col + 1)):
                    break
                block.append(rest.strip())
            value = " ".join(block)
        return " ".join(value.split()) + newline
    return ""


def project_path_problems(text: str) -> "list[str]":
    problems = []
    pinned = {*AI_REVIEW_JOB_SHA256.values(), *RISK_TIER_JOB_SHA256.values(), *PLATFORM_JOB_SHA256.values()}
    for job in workflow_jobs(text):
        body = without_comments(job)
        if not READS_PROJECT_PATH.search(body):
            continue
        name = re.match(r"[\w-]+", job)
        where = f"job {name.group(0) if name else '?'}"
        if not (PROJECT_PATH_RUN.search(body) and PROJECT_FROM_INPUT.search(body)):
            problems.append(f"{where} uses inputs.project-path without the project path check "
                            "(a relative path inside the checkout, no '..')")
            continue
        if job_digest(job) in pinned:
            continue  # any edit to a pinned job is reviewed through its digest
        all_steps = steps(job)
        first = all_steps[0] if all_steps else ""
        if not (PROJECT_PATH_RUN.search(first) and PROJECT_FROM_INPUT.search(first)
                and re.search(r"(?m)^\s+id: project-path\s*$", first) and not SKIPPABLE.search(first)):
            problems.append(f"{where}: the project path check is not its first step, with id: project-path and "
                            "no if: or continue-on-error")
        for st in all_steps[1:]:
            condition = step_condition(st)
            if ("${{" in condition or "}}" in condition) and not WHOLE_EXPRESSION.fullmatch(condition):
                problems.append(f"{where}: a step's if: mixes ${{{{ }}}} with other text (a second ${{{{ }}}}, or the "
                                "newline that if: | and if: > keep), which is always true")
                continue
            terms = top_level_terms(condition)
            if STATUS_FUNCTION.search(condition) and CHECK_PASSED not in terms \
                    and not any(BARE_SUCCESS.fullmatch(t) for t in terms):
                problems.append(f"{where}: a step runs after a failure without requiring {CHECK_PASSED} "
                                "(joined with &&)")
    return problems


# The job that holds the model key, pinned by content. Pattern checks cannot foresee every way to run
# pull request code (a shell glob, an expression in a path), so any edit to this job, in either copy,
# fails here until a maintainer reviews it and records the new digest (printed in the problem).
AI_REVIEW_JOB_SHA256 = {
    ".github/workflows/review.yml": "48c46c6ed65774fee2e2d1274fc29220b5b9339025fb7dc068c4ce9b13c9b91d",
    "java-spring-boot/.github/workflows/review.yml": "6bb8cac91aa6bbeece99d55adf482695c47ac031ccae85a0b70a8fabfa517b88",
}


def job_digest(job: str) -> str:
    return hashlib.sha256(job.rstrip("\n").encode("utf-8")).hexdigest()


def trusted_harness_problems(job: str, command: str) -> "list[str]":
    """Rules 11 and 13: the job runs the base commit's harness (command) on the pull request's
    checkout as data, and never a step in that checkout."""
    problems = []
    all_steps = steps(job)
    if not any("ref: ${{ github.event.pull_request.base.sha }}" in st and re.search(r"(?m)^\s+path: trusted\s*$", st)
               for st in all_steps):
        problems.append("no longer checks out the base commit into trusted/")
    review = [st for st in all_steps if command in st]
    if not review or not all(re.search(r"(?m)^\s+working-directory: trusted(/|\s*$)", st) for st in review):
        problems.append("no longer runs the base commit's harness (working-directory: trusted)")
    if not review or not all("--project" in st for st in review):
        problems.append("no longer reads the pull request's project as data (--project)")
    # The pull request's checkout is data: no step may enter it or run anything from it. The only
    # reference allowed is the --project argument and the checkout's own path: pr.
    for st in all_steps:
        rest = re.sub(r'--project\s+"[^"]*"', "", st)
        rest = re.sub(r"(?m)^\s+path: pr\s*$", "", rest)
        if re.search(r"(?m)^\s+working-directory: pr(/|\s*$)|(?<![\w.-])pr/|\bcd\s+\S*\bpr\b|/pr\b", rest):
            problems.append("runs a step in the pull request's checkout")
            break
    return problems


def ai_review_problems(job: str) -> "list[str]":
    """Rule 11: the job that holds the model key runs the base commit's harness on the pull request
    as data, with no cache and no write permission."""
    problems = trusted_harness_problems(job, "review.sh ai-review")
    if re.search(r"(?m)^\s+[\w-]+:\s*write\b", without_comments(job)):
        problems.append("has a write permission; it needs contents: read only")
    return problems


# The Risk tier job holds a token that can write to the pull request. Pattern checks cannot foresee
# every way to run pull request code (a variable that spells pr/, a checkout without path: pr), so it
# is pinned by content as the independent AI review is: any edit needs a reviewed digest update.
RISK_TIER_JOB_SHA256 = {
    ".github/workflows/review.yml": "ada6729b02980f8508113bb837ba84ffae8fa2feb5b7ea66b6a4f61566089e62",
    "java-spring-boot/.github/workflows/review.yml": "70a41c130236c1145f06d42709850629343068dade42aa40adbae26f173086b5",
}
PERMISSION_LINE = re.compile(r"^\s+[a-z-]+: (?:read|write|none)$")
YAML_REFERENCE = re.compile(r"(?::|^\s*-)\s+[&*][\w-]+|<<\s*:")


def permissions_problems(text: str) -> "list[str]":
    """Rule 13: permissions are plain blocks the line checks can read: `permissions:` alone on its
    line, then one unquoted `scope: read|write|none` per line. An inline value (write-all, a flow
    mapping), a quoted key or value, or a YAML anchor or alias could grant write unseen."""
    problems = []
    lines = without_block_scalars(without_comments(text)).splitlines()
    if any(YAML_REFERENCE.search(line) for line in lines):
        problems.append("uses a YAML anchor, alias or merge key, which these checks cannot follow")
    for i, line in enumerate(lines):
        m = re.match(r"^(\s*)[\"']?permissions[\"']?\s*:(.*)$", line)
        if not m:
            continue
        if m.group(2).strip():
            problems.append(f"writes permissions inline ({m.group(2).strip()}); write a block of "
                            "`scope: read|write|none` lines")
            continue
        indent = len(m.group(1))
        for following in lines[i + 1:]:
            if following.strip() and len(following) - len(following.lstrip()) <= indent:
                break
            if following.strip() and not PERMISSION_LINE.match(following.rstrip()):
                problems.append(f"has a permissions line that is not `scope: read|write|none`: {following.strip()}")
    return problems


def without_block_scalars(text: str) -> str:
    """Workflow text without the bodies of block scalars (run: | scripts and any other `key: |`)."""
    kept, skip = [], None
    for line in text.splitlines():
        indent = len(line) - len(line.lstrip())
        if skip is not None and (not line.strip() or indent > skip):
            continue
        skip = None
        kept.append(line)
        m = re.match(r"^(\s*(?:-\s+)?)[\w.-]+:\s*[|>][-+0-9]*\s*$", line)
        if m:
            # The scalar is what is indented beyond its key (for `- run: |`, the key's column, not
            # the dash's): a sibling key at that column ends it.
            skip = len(m.group(1))
    return "\n".join(kept)


# A plain block-style line: an unquoted key (optionally as a list item) with a value that is not a
# tag, anchor or alias, or a plain list item. Everything the line checks read is written this way.
PLAIN_KEY = re.compile(r"^\s*(?:-\s+)?[A-Za-z_][\w.-]*:(?:\s+(?![!&*]).*)?$")
PLAIN_ITEM = re.compile(r"^\s*-\s+(?![!&*{?:-])\S.*$")


def structure_problems(text: str) -> "list[str]":
    """Rule 13: the workflow is written in the plain block style the line checks read. Outside block
    scalars every line is an unquoted `key: value` or a `- item`; no value starts with a tag (!), an
    anchor (&) or an alias (*); no value is a flow mapping (a brace outside ${{ }}); no tab
    indentation; and every job under jobs: is `  <id>:` alone on its line. Anything else could hide a
    job or a grant from the checks (a one-line job, "perm\x69ssions", `? permissions`,
    `!!str permissions`, `&p permissions`)."""
    problems = []
    lines = without_block_scalars(without_comments(text)).splitlines()
    in_jobs = False
    for n, line in enumerate(lines, 1):
        if not line.strip():
            continue
        if line.startswith("jobs:"):
            in_jobs = True
            continue
        if not line[0].isspace():
            in_jobs = False
        shown = line.strip()[:60]
        if "\t" in line[: len(line) - len(line.lstrip(" \t"))]:
            problems.append(f"indents with a tab (line {n})")
        elif in_jobs and re.match(r"^  \S", line) and not re.match(r"^  [\w-]+:$", line.rstrip()):
            problems.append(f"declares a job that is not `  <id>:` alone on its line (line {n}: {shown})")
        elif re.match(r"^\s*(?:-\s+)?[\"']", line) and re.search(r"[\"']\s*:", line):
            problems.append(f"quotes a key (line {n}: {shown})")
        elif re.match(r"^\s*[?:](?:\s|$)", line):
            problems.append(f"uses a complex key (line {n})")
        elif re.search(r"(?::|^\s*-)\s+\[?\s*\{(?!\{)", line):
            problems.append(f"uses a flow mapping, a brace outside ${{{{ }}}} (line {n}: {shown})")
        elif re.search(r"(?::|^\s*-)\s+\[", line) and re.search(r"[\[,]\s*[{!&*?]", line.replace("${{", "")):
            problems.append(f"has a flow sequence element that is a mapping, tag, anchor or alias (line {n}: {shown})")
        elif re.search(r"(?::|^\s*-)\s+([\"'])", line) and not re.search(r"""(?::|^\s*-)\s+(?:"(?:[^"\\]|\\.)*"|'(?:[^']|'')*')\s*$""", line):
            problems.append(f"has a quoted value that does not end on its line (line {n}: {shown})")
        elif not (PLAIN_KEY.match(line) or PLAIN_ITEM.match(line)):
            problems.append(f"has a line that is not a plain `key: value` or `- item` (line {n}: {shown})")
    return problems


def permission_block(job: str) -> "set[str]":
    """The job's own permissions, as 'scope: level' strings."""
    m = re.search(r"(?m)^    permissions:\s*\n((?:      [^\n]*\n?)*)", without_comments(job))
    return {line.strip() for line in m.group(1).splitlines() if line.strip()} if m else set()


PR_WRITE = re.compile(r"(?m)^\s+(?:(?:pull-requests|issues):\s*write\b|permissions:\s*write-all\b)")


def pr_write_problems(job: str) -> "list[str]":
    """Rule 13: a job that can write to the pull request (labels, comments) runs no pull request
    code: it is the Risk tier job, running the base commit's harness (review.sh pr-status) on the pull
    request as data, with no cache and no other write permission. Only ci.yml's call of review.yml
    may grant the permission on, for that job."""
    if "review.sh pr-status" not in without_comments(job):  # a comment does not make it the Risk tier job
        return ["can write to the pull request (pull-requests or issues: write); only the Risk tier job "
                "(review.sh pr-status, from the base commit) may"]
    problems = trusted_harness_problems(job, "review.sh pr-status")
    if re.search(r"(?m)^\s*cache:|actions/cache", job):
        problems.append("restores a cache, which jobs running pull request code can write")
    checkouts = [st for st in steps(job) if "actions/checkout@" in st]
    if any("persist-credentials: false" not in st for st in checkouts):
        problems.append("leaves a token in a checkout (persist-credentials: false)")
    if re.search(r"(?m)^\s+permissions:\s*write-all\b", without_comments(job)):
        problems.append("has every write permission (write-all)")
    others = [m for m in re.findall(r"(?m)^\s+([\w-]+):\s*write\b", without_comments(job))
              if m not in ("pull-requests", "issues")]
    if others:
        problems.append(f"has another write permission ({', '.join(sorted(set(others)))})")
    if MODEL_KEY.search(job) or EVERY_SECRET.search(job):
        problems.append("reads a model key or every secret")
    # It must never fail the check: a failing job with continue-on-error leaves the review.yml call
    # at success, but a job that hits its own time limit is cancelled, and the call with it. So the
    # job and every step continue on error, every step has its own limit, and the limits add up to
    # less than the job's (measured on GitHub, December 2026).
    clean = without_comments(job)
    if not re.search(r"(?m)^    continue-on-error: true$", clean):
        problems.append("does not continue on error at job level, so its failure would fail the check")
    job_limit = re.search(r"(?m)^    timeout-minutes: (\d+)$", clean)
    step_limits = []
    for st in steps(job):
        st_clean = without_comments(st)
        limit = re.search(r"(?m)^\s+timeout-minutes: (\d+)$", st_clean)
        if not limit or not re.search(r"(?m)^\s+continue-on-error: true$", st_clean):
            problems.append("has a step without its own timeout-minutes and continue-on-error: true "
                            "(a job timeout cancels the review.yml call)")
            break
        step_limits.append(int(limit.group(1)))
    else:
        if not job_limit or sum(step_limits) >= int(job_limit.group(1)):
            problems.append(f"has step limits ({sum(step_limits)} min) that do not fit inside the job's "
                            f"timeout-minutes ({job_limit.group(1) if job_limit else 'none'})")
    return problems


PASS_THROUGH = re.compile(r"^      ([A-Z][A-Z0-9_]*_KEY): \$\{\{ secrets\.\1 \}\}(\s+#[^'\"]*)?$")
# GitHub resolves context properties case-insensitively: secrets.x_key, SECRETS.X_KEY, secrets['X_KEY'].
MODEL_KEY = re.compile(r"secrets\s*(?:\.\s*|\[\s*['\"])[a-z0-9_]*_key\b", re.I)
EVERY_SECRET = re.compile(r"secrets\s*:\s*inherit|tojson\s*\(\s*secrets\s*\)|secrets\s*\.\s*\*", re.I)


def secret_problems(job: str, workflow: str) -> "list[str]":
    """Rule 11: only the independent AI review step reads a model key (a secret named *_KEY). ci.yml
    may pass one on, in the secrets: block of the job that calls review.yml, and no job may expose
    every secret."""
    # Raw text: GitHub evaluates ${{ }} even on a shell comment line inside run:, so nothing is
    # stripped here; a comment that merely mentions a model key is flagged too.
    text = job
    problems = []
    if EVERY_SECRET.search(text):
        problems.append("exposes every secret (secrets: inherit or toJSON(secrets))")
    if re.search(r"secrets\s*\[", text, re.I):
        problems.append("reads a secret by index (secrets[...]); name it as secrets.NAME")
    if not MODEL_KEY.search(text):
        return problems
    if "review.sh ai-review" in text:
        outside = [st for st in re.split(r"(?m)^      - ", text)[1:]
                   if MODEL_KEY.search(st) and "review.sh ai-review" not in st]
        if outside or MODEL_KEY.search(re.split(r"(?m)^    steps:\s*$", text)[0]):
            problems.append("reads a model key outside the step that runs review.sh ai-review")
        return problems
    lines = [line for line in text.splitlines() if MODEL_KEY.search(line)]
    passes_on = workflow == "ci.yml" and "uses: ./.github/workflows/review.yml" in text \
        and re.search(r"(?m)^    secrets:\s*$", text) and all(PASS_THROUGH.match(line) for line in lines)
    if not passes_on:
        problems.append("reads a model key (a *_KEY secret); only the independent AI review step may")
    return problems


def workflow_jobs(text: str) -> "list[str]":
    """Each job's text under jobs:, starting with its id."""
    return re.split(r"(?m)^  (?=[\w-]+:\s*$)", text.split("\njobs:\n", 1)[-1])[1:]


def run_scripts(text: str) -> "list[tuple[int, str]]":
    """Each run: script of a workflow with the line it starts on: block scalars (run: |) and one-line
    runs, ${{ }} expressions replaced by a placeholder word."""
    lines = text.splitlines()
    scripts = []
    i = 0
    while i < len(lines):
        m = re.match(r"^(\s*)(?:- )?run:\s*(.*)$", lines[i])
        if not m:
            i += 1
            continue
        indent, rest = len(m.group(1)), m.group(2).strip()
        if rest in ("|", "|-", ">", ">-"):
            body, j = [], i + 1
            while j < len(lines) and (not lines[j].strip() or len(lines[j]) - len(lines[j].lstrip()) > indent):
                body.append(lines[j])
                j += 1
            strip = min((len(b) - len(b.lstrip()) for b in body if b.strip()), default=0)
            script = "\n".join(b[strip:] for b in body)
            scripts.append((i + 1, script))
            i = j
        else:
            scripts.append((i + 1, rest))
            i += 1
    return [(n, re.sub(r"\$\{\{.*?\}\}", "GHA_EXPRESSION", body, flags=re.S)) for n, body in scripts]


def script_problems(script: str) -> "list[str]":
    """Rule 12 for one script: it parses, and option lines continue a command."""
    problems = []
    lines = script.splitlines()
    for k in range(1, len(lines)):
        if re.match(r"^\s+--?[A-Za-z]", lines[k]):
            prev = lines[k - 1].rstrip()
            trailing = len(prev) - len(prev.rstrip("\\"))
            if trailing % 2 == 0:
                problems.append(f"line +{k + 1} looks like a continued option, but the line before does not end "
                                "in a single backslash (a doubled backslash splits the command)")
    if shutil.which("bash"):
        result = subprocess.run(["bash", "-n"], input=script, capture_output=True, text=True)
        if result.returncode != 0:
            problems.append("does not parse: " + " ".join(result.stderr.split())[:200])
    return problems


def committed_build_output(root: Path) -> "list[str]":
    """Rule 9: no build output is committed. The review gate builds itself from source; a committed
    target/ directory could carry classes that a careless build step would run instead."""
    if not (root / ".git").exists() or not shutil.which("git"):
        return []
    tracked = subprocess.run(["git", "-C", str(root), "ls-files", "-z"], capture_output=True, check=True).stdout
    paths = [p for p in tracked.decode("utf-8", "replace").split("\0") if p]
    projects = {p[: -len("pom.xml")] for p in paths if p == "pom.xml" or p.endswith("/pom.xml")}
    return [f"{p}: build output is committed (target/ is never trusted)"
            for p in paths if any(p.startswith(project + "target/") for project in projects)]


def main() -> int:
    problems = []
    for rulesets, workflows in SCOPES:
        wf_dir = ROOT / workflows
        if not wf_dir.is_dir():
            continue
        names = set()
        ci = wf_dir / "ci.yml"
        called = set(re.findall(r"uses:\s*\./\.github/workflows/([\w.-]+)", ci.read_text(encoding="utf-8"))) \
            if ci.is_file() else set()
        workflow_files = sorted([*wf_dir.glob("*.yml"), *wf_dir.glob("*.yaml")])
        for wf in workflow_files:
            text = wf.read_text(encoding="utf-8")
            events = triggers(text)
            if events is None:
                problems.append(f"{wf.relative_to(ROOT)}: on: is not a block mapping, so its events cannot be "
                                "checked (write each event on its own line under on:)")
                events = set()
            if "pull_request.labels" in text:
                problems.append(f"{wf.relative_to(ROOT)}: reads labels from the event payload, which a re-run "
                                "reuses; read them through the API when the job runs")
            if "REVIEW_APPROVALS" in text:
                # Approval comments must be filtered by real permission, never the author's own or edited.
                required = {"collaborators/$login/permission": "checks each approver's permission",
                            '"admin"': "accepts admin", '"maintain"': "accepts maintain",
                            "PR_AUTHOR": "excludes the pull request author",
                            "REVIEW_PR_AUTHOR": "passes the pull request author to the gate",
                            ".created_at == .updated_at": "drops edited comments",
                            '.user.type == "User"': "drops bots"}
                for needle, what in required.items():
                    if needle not in text:
                        problems.append(f"{wf.relative_to(ROOT)}: the approvals step no longer {what} "
                                        f"(expected {needle!r})")
                # The gate decides from another job's reports: it must never run the code under test.
                jobs = workflow_jobs(text)
                gate_jobs = [j for j in jobs if "review.sh gate" in j]
                if not gate_jobs or any("--evidence-dir" not in j or "review.sh evidence" in j for j in gate_jobs):
                    problems.append(f"{wf.relative_to(ROOT)}: the gate must read reports from a separate evidence "
                                    "job (review.sh gate --evidence-dir) and never run review.sh evidence itself")
                if not any("review.sh evidence" in j for j in jobs if j not in gate_jobs):
                    problems.append(f"{wf.relative_to(ROOT)}: no job runs review.sh evidence for the gate to read")
                if "author_association" in text:
                    problems.append(f"{wf.relative_to(ROOT)}: filters approvals by author_association, which "
                                    "is not repository access; check the approver's permission instead")
            # Above jobs: (on:, env:, defaults:) applies to every job: a model key read there would
            # reach the jobs that run pull request code. Declaring the optional secret is not reading it.
            header = text.split("\njobs:\n", 1)[0]
            problems += [f"{wf.relative_to(ROOT)}: {p}" for p in permissions_problems(text)]
            problems += [f"{wf.relative_to(ROOT)}: {p}" for p in structure_problems(text)]
            if re.search(r"(?m)^permissions:\s*write-all\b|^\s+(?:pull-requests|issues):\s*write\b", without_comments(header)):
                problems.append(f"{wf.relative_to(ROOT)}: grants write to the pull request at workflow level, which "
                                "reaches every job (grant it to the Risk tier job only)")
            declared = re.sub(r"(?m)^      [A-Z][A-Z0-9_]*_KEY:\s*\n        required: false\s*$", "", header)
            if MODEL_KEY.search(declared) or EVERY_SECRET.search(declared) or re.search(r"secrets\s*\[", declared, re.I):
                problems.append(f"{wf.relative_to(ROOT)}: reads a model key or every secret outside a job "
                                "(workflow-level env or defaults), which reaches every job")
            for job in workflow_jobs(text):
                job_id = (re.match(r"[\w-]+", job) or [None])[0]
                if "review.sh ai-review" in job:
                    problems += [f"{wf.relative_to(ROOT)}: job {job_id} (independent AI review) {p}"
                                 for p in ai_review_problems(job)]
                    pinned = AI_REVIEW_JOB_SHA256.get(str(wf.relative_to(ROOT)))
                    if pinned != job_digest(job):
                        problems.append(f"{wf.relative_to(ROOT)}: job {job_id} (independent AI review) changed; it "
                                        "holds the model key, so review the change, then set its entry in "
                                        f"AI_REVIEW_JOB_SHA256 to {job_digest(job)}")
                problems += [f"{wf.relative_to(ROOT)}: job {job_id} {p}" for p in secret_problems(job, wf.name)]
                calls_review = wf.name == "ci.yml" and re.search(r"(?m)^    uses: \./\.github/workflows/review\.yml\s*$", job)
                if calls_review:
                    # Passed on to review.yml, where only the Risk tier job takes the write.
                    if permission_block(job) - {"contents: read", "pull-requests: read", "pull-requests: write"}:
                        problems.append(f"{wf.relative_to(ROOT)}: job {job_id} grants review.yml more than contents: "
                                        "read and pull-requests: write")
                elif PR_WRITE.search(without_comments(job)):
                    problems += [f"{wf.relative_to(ROOT)}: job {job_id} (Risk tier) {p}" for p in pr_write_problems(job)]
                if "review.sh pr-status" in without_comments(job):
                    pinned = RISK_TIER_JOB_SHA256.get(str(wf.relative_to(ROOT)))
                    if pinned != job_digest(job):
                        problems.append(f"{wf.relative_to(ROOT)}: job {job_id} (Risk tier) changed; it can write to "
                                        "the pull request, so review the change, then set its entry in "
                                        f"RISK_TIER_JOB_SHA256 to {job_digest(job)}")
                if any(marker in job for marker in VERDICT_MARKERS) and re.search(r"(?m)^\s*cache:|actions/cache", job):
                    name = re.match(r"[\w-]+", job)
                    problems.append(f"{wf.relative_to(ROOT)}: job {name.group(0) if name else '?'} restores a cache, "
                                    "which jobs running pull request code can write; a job whose verdict judges the "
                                    "pull request (review gate, SBOM scan, CodeQL) must build from fresh downloads")
                if any(marker in job for marker in VERDICT_MARKERS):
                    problems += [f"{wf.relative_to(ROOT)}: job {job_id} {p}" for p in maven_fetch_problems(job)]
            problems += [f"{wf.relative_to(ROOT)}: {p}" for p in harness_problems(text)]
            problems += [f"{wf.relative_to(ROOT)}: {p}" for p in schedule_input_problems(text, events)]
            problems += [f"{wf.relative_to(ROOT)}: {p}" for p in project_path_problems(text)]
            problems += [f"{wf.relative_to(ROOT)}: {p}" for p in platform_job_problems(str(wf.relative_to(ROOT)), text)]
            for line, script in run_scripts(text):
                problems += [f"{wf.relative_to(ROOT)}:{line}: run script {p}" for p in script_problems(script)]
            if "pull_request" in events:
                names |= job_names(wf)
            if wf.name != "ci.yml" and events & {"push", "pull_request", "pull_request_target", "pull_request_review",
                                                 "merge_group"}:
                problems.append(f"{wf.relative_to(ROOT)}: runs on push or pull_request outside ci.yml, so the "
                                "gate does not cover it (make it workflow_call and call it from ci.yml)")
            if "workflow_call" in events and wf.name not in called:
                problems.append(f"{wf.relative_to(ROOT)}: reusable workflow not called from {workflows}/ci.yml")
            if not re.search(r"(?m)^permissions:", text):
                problems.append(f"{wf.relative_to(ROOT)}: no top-level permissions")
            for line in text.splitlines():
                if (m := USES.match(line)) and not m.group(1).startswith("./"):
                    ref = m.group(1).split("@", 1)[1] if "@" in m.group(1) else ""
                    if not re.fullmatch(r"[0-9a-f]{40}", ref):
                        problems.append(f"{wf.relative_to(ROOT)}: {m.group(1)} is not pinned to a commit SHA")
        for rs in sorted((ROOT / rulesets).glob("*.json")) if (ROOT / rulesets).is_dir() else []:
            for rule in json.loads(rs.read_text(encoding="utf-8")).get("rules", []):
                checks = [c["context"] for c in rule.get("parameters", {}).get("required_status_checks", [])]
                for dup in {c for c in checks if checks.count(c) > 1}:
                    problems.append(f"{rs.relative_to(ROOT)}: required check '{dup}' listed twice")
                for check in checks:
                    if check not in names:
                        problems.append(f"{rs.relative_to(ROOT)}: required check '{check}' matches no job of a "
                                        f"pull_request workflow in {workflows}/")
        for wf in workflow_files:
            if not (result := gate_needs(wf)):
                continue
            jobs, listed, body = result
            if jobs != listed:
                problems.append(f"{wf.relative_to(ROOT)}: Engineering Guardrails Gate needs {sorted(listed)}, "
                                f"but the workflow's jobs are {sorted(jobs)}")
            problems += [f"{wf.relative_to(ROOT)}: {p}" for p in gate_problems(body, listed)]
    root_owners = codeowners_entries((ROOT / ".github/CODEOWNERS").read_text(encoding="utf-8"))
    # The digest pin is only as strong as the review of its update: the validator and every pinned
    # workflow must be code-owned.
    for path in ["scripts/validate-configurations.py", *AI_REVIEW_JOB_SHA256, *RISK_TIER_JOB_SHA256,
                 *{path for path, _ in PLATFORM_JOB_SHA256}]:
        if (ROOT / path).is_file() and not owned(root_owners, path):
            problems.append(f"{path} pins or holds the model key but is not owned in .github/CODEOWNERS")
    registry = ROOT / "java-spring-boot/guardrails.yaml"
    if registry.is_file():
        for path in re.findall(r"\{path: ([^,]+), hook: (?:true|false), codeowners: true\}", registry.read_text(encoding="utf-8")):
            if not owned(root_owners, "java-spring-boot/" + path.strip()):
                problems.append(f"java-spring-boot/{path.strip()} is protected in guardrails.yaml but not owned in .github/CODEOWNERS")
    shared = ROOT / "shared-engineering-policies" / "schemas"
    for directory, files in SCHEMA_COPIES.items():
        for name in files:
            copy = ROOT / directory / name
            if copy.is_file() and copy.read_bytes() != (shared / name).read_bytes():
                problems.append(f"{directory}/{name} differs from shared-engineering-policies/schemas/{name}")
    review_sh = ROOT / "java-spring-boot/tools/review/review.sh"
    if review_sh.is_file():
        problems += [f"java-spring-boot/tools/review/review.sh: {p}"
                     for p in review_script_problems(review_sh.read_text(encoding="utf-8"))]
    problems += committed_build_output(ROOT)
    if problems:
        print("Configuration problems:\n  " + "\n  ".join(problems))
        return 1
    print("Configuration consistent: required checks, action pins, workflow permissions, schema copies, "
          "gate coverage and fail-closed filter, CODEOWNERS coverage.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
