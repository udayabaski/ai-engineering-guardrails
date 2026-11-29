# Security policy

## Reporting a vulnerability

Please report vulnerabilities privately through GitHub: **Security → Report a vulnerability** on
this repository. Do not open a public issue for a vulnerability. Include the affected file or
workflow, how to reproduce it, and the impact you expect. You should receive a response within
five working days.

## Scope

In scope:
- The Java template and reference service (`java-spring-boot/`), including its gates, hooks and
  agent-security configuration: for example a hook or permission rule an AI agent can bypass, a
  protected path that is not protected, or a gate that can be disabled without review.
- The generator and scripts (`scripts/`), the harness and the review orchestration tools.
- The CI workflows and rulesets (`.github/`), for example an unpinned action or a script injection.

Out of scope: vulnerabilities in third-party dependencies that are already tracked by Trivy and
Dependabot (report them upstream), and findings in deliberately defective code under
`java-spring-boot/examples/defects/` and `java-spring-boot/reference/order-service/examples/defects/`,
which exists to be caught.

## Supported versions

Only the `main` branch is supported. Projects generated from the template own their copy and should
apply fixes from `main` as they are published in `CHANGELOG.md`.

## How this repository protects itself

Actions are pinned to full commit SHAs, downloaded tools are verified by checksum, Gitleaks scans the
full history, Trivy and CodeQL run on every pull request and daily, and secret scanning with push
protection is enabled. The controls an AI coding agent works under are described in
`java-spring-boot/docs/agent-security.md`.
