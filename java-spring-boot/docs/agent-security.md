# AI agent security

Application security protects the software from its users: injection, authentication,
authorization, vulnerable dependencies, data leakage, insecure configuration (see `policy.md`).
Agent security protects the development environment from the coding agent and from anything that
can steer it: prompt injection, excessive tool permissions, unauthorized file access, quality-gate
manipulation, credential exfiltration, untrusted command execution. They are separate boundaries
and need separate controls.

## How strong each control is

| Strength | Meaning | Examples here |
|---|---|---|
| **Boundary** | Enforced outside the agent; holds even if the agent is fully compromised by a prompt injection | OS sandbox, credentials that are not present, CI, CODEOWNERS and branch rulesets |
| **Guardrail** | Enforced by the agent client; stops ordinary mistakes and naive attacks, but a determined command can be shaped to evade a pattern | Permission rules, hooks |
| **Instruction** | Text the model reads; shapes behavior, enforces nothing | `AGENTS.md`, `CLAUDE.md`, reviewer prompts |

Design rule: every risk that matters has a boundary. Guardrails reduce noise in front of it, and
instructions explain why.

## Controls

| Control | Claude Code (`.claude/settings.json`) | Codex (`.codex/`) | GitHub Copilot coding agent | Strength |
|---|---|---|---|---|
| Filesystem sandbox | `sandbox.enabled`: bash runs in an OS sandbox; writes allowed only in the project and the Maven cache; `sandbox.filesystem.denyRead` blocks credential directories | `sandbox_mode = "workspace-write"` | Runs in an ephemeral GitHub Actions runner | Boundary |
| Network restrictions | `sandbox.network.allowedDomains`: only Maven repositories; `WebFetch`, `curl`, `wget`, `ssh` ask first | `network_access = false` | Repository setting: Copilot agent firewall allowlist | Boundary (sandbox), guardrail (ask rules) |
| Command execution policy | `permissions.deny`/`ask`; `guard-bash.sh` asks or denies on shell gate edits, skipped gates, git-hook changes, environment dumps, `curl … \| sh` | `approval_policy = "on-request"` | Runs only in its runner; changes arrive as a PR | Guardrail |
| MCP server policy | `enableAllProjectMcpServers: false`; no `.mcp.json`; adding one needs code-owner review | No `[mcp_servers]` configured | Repository setting: MCP configuration, reviewed by admins | Guardrail plus review boundary |
| Secret isolation | Credential files denied for `Read` and in the sandbox; `sandbox.credentials.envVars` withholds tokens; no production credentials on developer machines | `shell_environment_policy` excludes `*TOKEN*`, `*SECRET*`, `*PASSWORD*`, `*_KEY` | Only secrets placed in the `copilot` environment are visible; put none there | Boundary when the secret is absent; guardrail otherwise |
| Read-only reviewers | Reviewer agents declare only `Read, Grep, Glob` | Reviewer agents set `sandbox_mode = "read-only"` | Reviewer agents declare `tools: [read, search]` | Guardrail (client-enforced tool lists) |
| Dependency approval | `npm`/`pip`/`brew install`, `npx` and `docker run` ask; `pom.xml` edits ask (hook) and need code-owner review | Workspace sandbox, no network | PR review | Boundary: CODEOWNERS on build files; guardrail: ask rules |
| Audit trail | `audit-log.sh` appends every tool call (secrets redacted) to `.claude/audit/actions.jsonl`; session transcripts in `~/.claude/projects` | Session logs in `~/.codex` | Agent session logs and the PR | Record, not prevention |
| Token and execution budgets | Interactive sessions: a human watches. Headless or CI: run with `--max-turns` and a job `timeout-minutes`; set spend limits in the Anthropic Console | Headless: job timeout | Bounded by Actions minutes and session limits | Boundary in CI (timeouts), instruction otherwise |
| Human approval boundaries | Gate files ask (hook); `bypassPermissions` mode disabled; pushes and `gh` ask | `approval_policy = "on-request"` | Every change is a PR | Boundary: CODEOWNERS plus the rulesets in `.github/rulesets/` |

`AgentSecurityPolicyTest` keeps this configuration from being weakened silently: it fails if a
credential deny rule is removed, the sandbox is turned off, bypass mode is re-enabled, an unreviewed
`.mcp.json` appears, Codex loses its workspace sandbox, or a hook stops making the expected decision
on known safe and unsafe commands.

## What is not covered

- **Prompt injection itself** cannot be prevented by configuration: any text the agent reads (a
  dependency's README, an issue, a web page, tool output) can contain instructions. The controls above
  limit what an injected instruction can *do*: no credentials to steal, no network to send them to,
  no gate change without a human.
- **Hooks and permission rules are patterns.** `bash -c "$(printf ...)"` evades a pattern; only the
  sandbox and absent credentials hold against a determined attempt. Keep `sandbox.enabled` on.
- **Validation:** the configuration is schema-validated and the hooks are unit-tested, but the
  sandbox's runtime behavior depends on the client version and operating system. Check it once on
  each developer platform: `curl https://example.com` and `cat ~/.ssh/id_ed25519` should both be
  refused inside a session.
- **Copilot's controls are repository settings**, not files: configure the firewall allowlist, the
  MCP configuration and the `copilot` environment in the repository's settings.

## Rules for people
- Never give an agent production credentials, a personal access token with write scopes, or a
  cloud profile. Use short-lived, least-privilege credentials in CI, not on the developer machine.
- Approve an "ask" only after reading the command. An unexpected request to read, encode or send
  data is a sign of prompt injection: stop the session.
- Add an MCP server only through a reviewed `.mcp.json` change, with the server's source, version and
  the tools it exposes listed in the PR.
