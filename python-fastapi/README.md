# Python / FastAPI (planned, next stack)

Not started. Nothing here has been measured, so this stack makes no claims yet.

Done means all of the following:
1. A tiny FastAPI sample app equivalent to the Java one (a validated, bounded endpoint, problem-detail errors, health probes) that passes one local gate command.
2. Gate tools chosen from the candidates in [layer-model.md](../shared-engineering-policies/layer-model.md#tool-mapping): ruff (lint, format and the bandit `S` rules), mypy or pyright strict, import-linter, pytest + coverage, Gitleaks, CycloneDX + Trivy.
3. A harness implementing the [measurement protocol](../shared-engineering-policies/measurement-protocol.md), with cases for every [taxonomy](../shared-engineering-policies/defect-taxonomy.md) class, each with a fix variant.
4. A `RESULTS.md` compared class by class with [the Java results](../java-spring-boot/examples/defects/RESULTS.md). Classes Python's tools miss are reported as misses.

Questions to answer with measurements, not assumptions: does strict typing catch `COR-NULL` as reliably as NullAway does? Does bandit model `pathlib` traversal when FindSecBugs does not? Which candidate tools catch nothing uniquely and should be dropped?
