# Static-analysis exclusion registry

Every way of silencing a static-analysis finding is listed here: filter-file exclusions, suppression
annotations and comments, and threshold or rule changes. Anything not listed is not approved.

## Rules
1. **Human approval first.** An agent may propose an exclusion with evidence; only a code owner approves it. The same applies to suppression annotations (`@SuppressWarnings`, `@SuppressFBWarnings`), suppression comments (`NOPMD`, `spotless:off`) and any change to static-analysis configuration (`config/`, the plugin configuration in `pom.xml`).
2. **Never lower a threshold to pass.** SpotBugs stays at `threshold` Low and `effort` Max. Disabling a detector or a whole rule category is not an exclusion; it is a gate change.
3. **Narrowest scope the tool allows.** Prefer, in order: fix the code; one method; one class; exact types; one rule. Never a package wildcard or a whole detector without a documented reason why nothing narrower works.
4. **Justification and evidence.** Each entry says why the finding is a false positive, or why the risk is mitigated elsewhere, and names the tests that prove it.
5. **Regression tests both ways.** A *negative* test shows genuinely unsafe code is still reported despite the exclusion. A *positive* test shows the legitimate code passes.
6. **Source suppressions are checked.** `SuppressionRegistryTest` fails the build when a source file contains a suppression that this registry does not list for that file and rule.

## Filter-file exclusions

| Id | Tool and rule | Scope | Justification | Regression tests | Approval |
|---|---|---|---|---|---|
| EX-1 | SpotBugs `SPRING_ENDPOINT` (FindSecBugs) | All classes (`config/spotbugs/exclude.xml`) | Informational: reports every controller method as an entry point; not a defect. Endpoints are covered by security review and tests. | – (informational detector) | Repository owner, 2026-11-27 |
| EX-2 | SpotBugs `EI_EXPOSE_REP2` | Constructors (`<init>`) storing a field of exactly `org.springframework.kafka.core.KafkaTemplate`, `tools.jackson.databind.json.JsonMapper` or `io.micrometer.core.instrument.MeterRegistry` (`config/spotbugs/exclude.xml`) | Constructor injection stores container-managed, shared collaborators by design. Reported 4 times on the order service, all false positives. | Negative: order-service cases `exclusion-ei-caller-collection` (a caller's list is still reported) and `exclusion-ei-unlisted-framework-type` (a Spring type outside the allowlist is still reported). Positive: the order-service baseline, which injects all three types, must report nothing. | Repository owner, 2026-11-28: explicit allowlist, no package wildcards, constructors only |
| EX-3 | SpotBugs `THROWS_METHOD_THROWS_CLAUSE_BASIC_EXCEPTION` | Methods with parameter `HttpSecurity` returning `SecurityFilterChain` (`config/spotbugs/exclude.xml`) | Spring Security's `HttpSecurity.build()` declares `throws Exception`; the configuration method cannot avoid it. | Negative: order-service case `exclusion-throws-outside-security` (another method declaring `throws Exception` is still reported). Positive: the order-service baseline (`SecurityConfig`) must report nothing. | Repository owner, 2026-11-28: exact pattern, HttpSecurity parameter and SecurityFilterChain return only |

## Resolved without an exclusion

| Id | Tool and rule | Where | Resolution | Evidence | Note |
|---|---|---|---|---|---|
| EX-4 | SpotBugs `CRLF_INJECTION_LOGS` (FindSecBugs) | `example.orders.service.OrderNotifier.onOrderPlaced` | Proposed as a method-level exclusion; not approved. The code now logs a constant message and puts the order id in a structured key-value field (SLF4J fluent API). No exclusion exists. | `StructuredLoggingSafetyTest`: CR/LF in message arguments, key-value fields, exception messages and multi-line stack traces stay inside one ECS JSON record, including through `OrderNotifier.onOrderPlaced`; the production configuration must use ECS and ship no custom Logback or Log4j2 file; a negative control shows plain-text logs are forgeable. | FindSecBugs does not analyze the fluent logging API, so it would not report forging through `log.atWarn()` either. Log-forging safety rests on the structured format, which the test guards, not on the detector. |

## Source suppressions

None. Add a row per suppression: `| path | annotation or comment | rule | justification | approval |`.

| File | Suppression | Rule | Justification | Approval |
|---|---|---|---|---|
