# AI reviewer recall

The [routing evaluation](routing-evaluation.md) measures whether a seeded defect reaches the
reviewer that owns it. This measures the other half: when the owner reviews the change, does it find
the defect, and does it leave the fixed version alone?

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
  reviewer, not the routing. RECALL.md also reports **end to end**: routed to the owner, and found.
- **Two pull requests per case:** the defect (`src/`) and the fix (`fix/src/` plus the case's
  test). A fix identical to the project's own code is not a pull request and is skipped.
- **Found:** a finding of medium severity or above on a production file the change touches. On the
  fix, the same is a **false alarm**. This is a proxy: it does not check that the finding names the
  seeded defect rather than another real problem in the same file. Read the saved reviews
  (`reviews/<suite>/<case>/<variant>/<reviewer>.json`) before quoting a number.
- **Did not run** (no key, a provider error, an answer still invalid after the retry, the
  deadline) is reported separately and never counted as missed.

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
