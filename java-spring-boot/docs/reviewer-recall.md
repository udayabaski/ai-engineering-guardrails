# AI reviewer recall

The [routing evaluation](routing-evaluation.md) measures whether a seeded defect reaches the
reviewer that owns it. This measures the other half: when the owner reviews the change, does it find
the defect, and does it leave the fixed version alone?

**A run spends money and sends the seeded cases to a model provider: a person approves it (the
agent rules forbid contacting outside hosts without approval), and it never runs in CI (`--run` is
refused when `CI` is set).** Run it on a trusted commit (`main`).

```sh
tools/review/review.sh recall                    # estimate only: nothing is sent
tools/review/review.sh recall --no-gate-only     # the same, for the defects no gate catches
tools/review/review.sh recall --run              # review every case with the configured model
tools/review/review.sh recall --run --case sql-injection --case order-service/cross-tenant-read
```

## Method

- **Same reviewer as CI.** Each review is the independent AI review the CI job runs
  (`review.independent` in `guardrails.yaml`, [review-orchestration.md](review-orchestration.md)):
  the reviewer's instructions and the policy as the system prompt, the pull request (diff and
  changed files) as untrusted data, no tools, and an answer checked against the review schema, with
  one retry. Provider, model and key come from the same settings and repository variables
  (`AI_REVIEW_PROVIDER`, `AI_REVIEW_MODEL`, `AI_REVIEW_API_KEY`), so any supported vendor works.
- **Only the owner reviews**, whether or not routing would have chosen it: this measures the
  reviewer, not the routing. `code-reviewer`, the general reviewer every production change gets, owns no
  case, so this does not measure it yet; its precision, like the specialists', is unmeasured. RECALL.md also reports **end to end**: routed to the owner, and found.
- **Two pull requests per case:** the defect (`src/`) and the fix (`fix/src/` plus the case's
  test). A fix identical to the project's own code is not a pull request and is skipped.
- **Found:** a finding of medium severity or above on a production file the change touches. On the
  fix, the same is a **false alarm**. This is a proxy: it does not check that the finding names the
  seeded defect rather than another real problem in the same file. Read the saved reviews
  (`reviews/<suite>/<case>/<variant>/<reviewer>.json`) before quoting a number.
- **Did not run** (no key, a provider error, an answer still invalid after the retry, the
  deadline) is reported separately and never counted as missed.

## Safeguards

- **Without `--run` nothing is sent**, and the estimate writes nothing under `--out` (it copies the
  cases to a temporary directory and deletes it).
- **The estimate says where requests go** ("Sent to": the provider's API, a `base_url`, or the
  command a `command` provider runs, as a JSON array). Anything outside printable ASCII in it is
  escaped, so control characters, bidi marks or a lookalike letter in a host cannot disguise it. If
  the checked-out `guardrails.yaml` sets a `base_url` or a `command` itself, `--run` is refused
  unless you pass `--trust-endpoints` after checking that line: a branch could otherwise point your
  key at a host of its choosing. Setting `AI_REVIEW_BASE_URL` yourself needs no flag.
- **Only the case's own files are sent.** A symbolic link anywhere on the way to them is refused:
  the case directory, a link between it and its files (`fix/` pointing elsewhere), a link inside
  them, the suite's `examples/defects`, and the project path of a file the case changes (a linked
  directory there would put an outside file into the diff). The owner in `case.json` must be a
  reviewer whose agent file is a regular file in `.claude/agents` (it names the file sent as the
  reviewer's role and the file the review is written to).
- **The key** is passed only to the provider client, which scrubs it from error messages; it is not
  written to any result file.
- **`--out` must be new or empty**, so runs never mix. One review that fails is reported as failed;
  the others' results are kept.

## Cost

Without `--run` the command prints the number of reviews and an estimate of the input tokens
(characters / 4) and the ceiling on output tokens. Price that with your provider's rates. With the
default model, all 66 cases are 114 reviews and about 690,000 input tokens; the 19 defects no gate
catches are 38 reviews and about 236,000. Each run is one sample: a model's answers vary, so repeat
a run before comparing models or prompts.

## Results

A run writes `recall.json`, `RECALL.md` and every review to `--out` (default `target/recall`; a
directory that already holds reviews is refused, so runs never mix). The results name the provider
and model; to publish them, copy `RECALL.md` to `examples/defects/` with the run's date.

No results are published yet: the measurement needs a key and money, and is run by a maintainer.
