# Review challenge (not production source)
Executable versions of most of these, with measured results, are in [`defects/`](defects/RESULTS.md). The JPA N+1, the lost update on a JPA entity and the `@Transactional` self-invocation below are not executable yet, because the sample has no persistence; they become cases with the first Testcontainers database.

These fragments are deliberately flawed; do not deploy them. Expected findings are hypotheses until tools and tests are run.

## Boxing
```java
Integer count = 0;
for (int i = 0; i < n; i++) { count += i; }
```
Expected: performance reviewer notices implicit boxing in a loop. Use a primitive accumulator if semantics permit. Measure with JMH; the exact allocation cost is JVM-dependent.

```java
Integer value = Integer.valueOf(42);
return Integer.valueOf(value.intValue());
```
Expected: PMD/SpotBugs candidate for redundant boxing; verify actual rule output.

## Missing object-level authorization
```java
@GetMapping("/orders/{id}")
Order getOrder(@PathVariable long id) { return repository.findById(id).orElseThrow(); }
```
Expected: if this is a private order API, scope the lookup to the authenticated owner/tenant and test that another user cannot access it. Authentication alone does not establish authorization.

## N+1 query
```java
return orders.stream().map(o -> o.getItems().size()).toList();
```
Expected: with lazy associations, could execute one extra query per order. Measure SQL count and choose a projection or explicit fetch plan; consider pagination.

## Lost update
```java
if (inventory.getAvailable() > 0) {
  inventory.setAvailable(inventory.getAvailable() - 1);
  repository.save(inventory);
}
```
Expected: concurrent transactions may oversell without appropriate locking or conditional update. Verify under concurrent requests.

## Proxy boundary
```java
public void process() { persist(); }
@Transactional
public void persist() { /* write data */ }
```
Expected: ordinary proxy-based Spring AOP may not apply transactional advice to self-invocation. Check configuration and test rollback.
