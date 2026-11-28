# Defect taxonomy

Stack-neutral defect classes. Every seeded case in every stack carries one of these ids in `case.json`
(`"taxonomy"`), so detection results can be compared across stacks: "does the Python stack catch
`SEC-PATH-TRAVERSAL` where the Java stack does not?".

**Owner** is the layer that *should* own the class in a well-configured stack (see
[layer-model.md](layer-model.md)). It is a hypothesis that each stack's measurements confirm or refute.
When measurements disagree with this column, record the result. Do not adjust the cases until they
agree.

- **static**: a deterministic tool can recognize the pattern in source, bytecode or history.
- **test**: the defect is about behavior or intent. Only a test that encodes the requirement catches it, and a reviewer must ask for that test.
- **reviewer**: no practical test fails. Catching it takes judgment backed by a measurement (benchmark, stress test, load test).

| Id | Class | Owner | Why | Evidence that closes it |
|---|---|---|---|---|
| `SEC-INJECTION` | Untrusted input reaches a query, command or interpreter | static | Taint analysis recognizes sinks | Parameterized API; injection test against a real backend |
| `SEC-SECRET` | Credential committed to source or history | static | Secret scanners match key formats | Secret from configuration/secret store; rotation |
| `SEC-PATH-TRAVERSAL` | Request data escapes a base directory | static | Taint analysis, *if* the tool models the file API used | `../` negative test |
| `SEC-AUTHZ-OBJECT` | Object fetched without checking the caller may see it (IDOR/BOLA) | test | Ownership is a business rule, not a code pattern | Cross-user / cross-tenant access test |
| `SEC-WEAK-RANDOM` | Non-cryptographic RNG for a security value | static | Known API pattern | CSPRNG with ≥128 bits |
| `SEC-SENSITIVE-LOG` | Secrets or personal data written to logs | test | Tools see "a value is logged", not what the value is | Log-capture test asserting the value is absent |
| `PERF-BOXING` | Avoidable boxing/allocation on a hot path | static or reviewer | Only some syntactic forms are recognized | Benchmark (JMH, pytest-benchmark, Go benchmarks) |
| `PERF-N-PLUS-ONE` | One round trip per item instead of one batch | test | Requires knowing a batch API exists | Query/round-trip count test |
| `COR-NULL` | Dereference of a possibly-absent value | static | Null-safety type systems | Compile/type-check error, or a missing-key test |
| `COR-OVERFLOW` | Arithmetic overflows before widening/saturating | static | Known widening patterns only | Boundary-value test |
| `COR-MONEY-FLOAT` | Money in binary floating point | test | Floating-point arithmetic is legal code | Exact-decimal test cases (`0.29`, `19.99`) |
| `COR-REFERENCE-EQUALITY` | Identity comparison where value equality was meant | static | Known API pattern | Test with a non-interned/non-identical value |
| `REL-SWALLOWED-ERROR` | Error caught and silently turned into a default | static or test | Tools match only specific forms (e.g. empty blocks) | Negative test that expects the error |
| `REL-RACE` | Check-then-act on shared state | static or reviewer | Detectors match specific types and idioms | Concurrency stress test (jcstress, `-race`, threads) |
| `REL-UNBOUNDED-INPUT` | No upper bound on request size or collection length | test | Missing constraints are invisible to pattern matchers | Abuse-case test with an oversized request |
| `ARCH-DI` | Dependency obtained in a way the architecture forbids | static | Architecture rules as tests | Architecture rule |
| `ARCH-LAYERING` | Dependency points the wrong way across layers | static | Architecture rules as tests | Architecture rule |
| `OPS-EXPOSURE` | Operational endpoints or diagnostics exposed publicly | test | Configuration, not code | Exposure guard test |
| `PERF-REPEATED-WORK` | Work repeated per call or iteration that could be done once (string building in a loop, regex compiled per call) | static or reviewer | Some forms are known patterns; others are ordinary API calls | Benchmark, or allocation profile |
| `PERF-EAGER-LOG` | Log message built even when the level is disabled | static | Concatenation inside a log call is a known pattern | Parameterized or lazy logging; benchmark at production log level |
| `COR-EQUALITY-SEMANTICS` | Equality that compares the wrong thing (scale-sensitive decimals, `equals` without `hashCode`) | static | Known API contracts | Test with equal values of different representation; hash-based collection test |
| `COR-COLLECTION-MUTATION` | Collection modified while it is iterated | static | Known loop pattern | Test with adjacent matching elements |
| `COR-SWITCH-COVERAGE` | A branch over a closed set silently ignores a value (a new enum constant falls through) | static | Exhaustiveness is checkable for closed types | Exhaustive switch expression; test for every value |
| `REL-RESOURCE-LEAK` | File, stream, socket or connection not closed on every path | static | Obligation analysis for known resource types | try-with-resources; leak test under load |
| `REL-LOST-CAUSE` | Exception rethrown without its cause | static | Known rethrow pattern | Test asserting the cause is preserved |
| `REL-INTERRUPT` | Thread interruption swallowed instead of restored or propagated | test | Catching `InterruptedException` is legal; what matters is the flag afterwards | Test that the interrupt flag survives the call |
| `REL-UNSAFE-PUBLICATION` | Shared object published without a happens-before edge (double-checked locking on a non-volatile field) | static or reviewer | Known idiom; other forms need memory-model reasoning | Holder idiom or `volatile`; jcstress |
| `MAINT-COMPLEXITY` | Method too complex or deeply nested to review and test confidently | static | Complexity metrics, once a threshold is chosen | Complexity threshold; refactoring with characterization tests |
| `MAINT-NAMING` | Names that break the language's conventions | static | Naming rules are syntactic | Naming rule |
| `SEC-TENANT-ISOLATION` | Data of one tenant reachable by another tenant | test | A query that forgets the tenant filter is still a valid query | Cross-tenant access test |
| `SEC-DATA-EXPOSURE` | Internal fields or persistence objects returned to clients | static or test | Visible as a dependency from the API layer on persistence types | Architecture rule; serialization test asserting absent fields |
| `REL-BOUNDARY-BYPASSED` | A declarative boundary (transaction, async, cache) silently not applied, for example a proxied method called from its own class | static or test | Proxy-based frameworks only intercept calls through the proxy | Architecture rule on self-invocation; behavior test of the boundary |
| `REL-TX-ROLLBACK` | A failure commits partial work because the rollback rule does not cover it | test | Rollback rules are configuration of legal code | Test that a failure leaves no partial data |
| `REL-UNBOUNDED-RESOURCE` | Thread pool, queue or cache without an upper bound | test | Defaults are often unbounded; nothing in the code looks wrong | Configuration test asserting the bound |
| `REL-UNSAFE-SHUTDOWN` | Shutdown drops in-flight work | test | Lifecycle behavior is configuration | Lifecycle test: in-flight work completes on shutdown |
| `REL-MISSING-TIMEOUT` | Remote call without connect or read timeout | test | A missing setting is invisible | Failure test against a slow server |
| `REL-DUPLICATE-PROCESSING` | A redelivered message or retried request is applied twice | test | At-least-once delivery is a property of the system, not the code | Duplicate-delivery test |
| `REL-GENERIC-EXCEPTION` | An API declares or throws a generic exception type, hiding what can fail | static | Known declaration pattern | Specific exception types |
| `COR-STALE-CACHE` | A cached value survives the change that invalidates it | test | Missing eviction is invisible | Read-after-write test through the cache |
| `COR-SHARED-MUTABLE-STATE` | An object keeps a caller's mutable data, so later changes leak in or out | static | Stores of known mutable types | Defensive copy; test mutating the original |
| `OPS-UNSAFE-MIGRATION` | Schema migration that fails or locks on a populated database | test | Migrations pass on empty test databases | Migration test against a database with data |
| `OPS-UNVALIDATED-CONFIG` | Invalid configuration accepted at startup, failing later at runtime | test | Missing validation is invisible | Startup test with invalid values |
| `OPS-HIGH-CARDINALITY` | Metric tagged with unbounded values (ids, users) | test | Any string is a legal tag | Test asserting the allowed tag keys |
| `SEC-SSRF` | The server fetches a URL the caller controls, reaching internal hosts | test | Taint tools model some HTTP clients, not all | Test that internal and non-allowlisted hosts are refused before connecting |
| `SEC-MASS-ASSIGNMENT` | Request binding sets fields the caller must not control (roles, owner, price) | test | Binding a field is legal code | Test that a privileged field in the request has no effect |
| `SEC-DESERIALIZATION` | Native deserialization of untrusted bytes | static | Known API | Data formats with explicit types (JSON to records) |
| `SEC-XXE` | XML parser resolves external entities from untrusted input | static | Known parser configuration | Hardened parser; test with an external-entity document |
| `REL-RETRY-STORM` | Retries without a limit or backoff amplify a failure | test | A retry loop is legal code | Test that attempts are bounded and spaced |
| `REL-DEADLOCK` | Locks acquired in inconsistent order | test or reviewer | Lock order across call sites is a global property | Concurrent test with opposite-order calls and a timeout |
| `REL-TIMEOUT-BUDGET` | Each step gets the full timeout, so the total exceeds the caller's budget | test | Each timeout looks reasonable on its own | Test of total elapsed time with slow dependencies |
| `COR-DATE-TIME` | Date handling that depends on shared mutable formatters, the default time zone or the system clock | static or test | Some forms are known APIs | Immutable formatters with an explicit zone; tests with a fixed clock |
| `ARCH-CYCLE` | Packages that depend on each other in a cycle | static | Visible in the dependency graph, once a rule checks it | Architecture rule: slices free of cycles |
| `OPS-RESOURCE-EXHAUSTION` | Unbounded growth of an in-memory structure keyed by request data | test | Missing bounds are invisible | Test with many distinct keys asserting the bound |

## Adding a class
Add a row before you add the first case that needs it. Use a prefix from `SEC`, `PERF`, `COR`,
`REL`, `ARCH`, `MAINT`, `OPS` or `SUPPLY`. Keep the class stack-neutral: if it only makes sense in one
language, it is a case of an existing class, not a new class.
