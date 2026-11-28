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

## Adding a class
Add a row before you add the first case that needs it. Use a prefix from `SEC`, `PERF`, `COR`,
`REL`, `ARCH`, `OPS` or `SUPPLY`. Keep the class stack-neutral: if it only makes sense in one
language, it is a case of an existing class, not a new class.
