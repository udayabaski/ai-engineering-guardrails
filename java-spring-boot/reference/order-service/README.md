# Order service (reference)

A realistic Spring Boot service for the guardrails that a small sample application cannot show:
security with ownership and tenant checks, transactions, idempotency, PostgreSQL with Flyway, Kafka
with an outbox and an idempotent consumer, Redis caching, bounded async work, outbound timeouts and
observability. The starter in [`../../`](../../) stays the lightweight template; this service is the
worked example.

It is held to the same gate as the starter: it uses the starter's PMD ruleset and SpotBugs
exclusions (`../../config`) and its Maven wrapper.

```sh
cd java-spring-boot/reference/order-service
../../mvnw -B clean verify      # needs Docker: integration tests start PostgreSQL, Kafka and Redis
```

## API

| Method | Path | Who | Notes |
|---|---|---|---|
| `POST` | `/orders` | customer | Requires an `Idempotency-Key` header (per customer). Reserves stock for every item or none. A repeat with the same key and body replays the order (201), also while the first request is still running (it waits for it, up to 2 s); a different body is 422. 409 is out of stock (`type` `urn:orders:problem:out-of-stock`, final), or `urn:orders:problem:idempotency-key-in-use` with `Retry-After: 1` when a request with the same key is still running after 2 s (retry to replay) |
| `GET` | `/orders/{id}` | owner, or staff of the tenant | Another customer's or tenant's order is a 404, so ids do not leak |
| `GET` | `/orders?page=&size=` | customer (own orders), staff (tenant) | The server caps `size` at `orders.max-page-size` |
| `POST` | `/orders/{id}/cancel` | owner or staff | Releases stock; the cache is evicted after commit, before the response. If Redis is down the cancel is committed but the request fails (5xx); retrying is safe and evicts again |
| `GET` | `/orders/stats` | staff | Counts per status |
| `POST` | `/admin/inventory` | staff | `text/csv` lines `sku,price,available`; all or nothing |

Authentication is a JWT (resource server): `sub` is the user, the `tenant` claim the tenant, the
`roles` claim `CUSTOMER` or `STAFF`. `src/main/resources/dev-jwt-public.pem` is a development key
only; production sets `JWT_PUBLIC_KEY_LOCATION`.

**Dead-lettered payments.** A payment message that can never succeed goes to `payments.events.DLT`
at once; one that fails for another reason gets a few quick retries first. While the database is
unreachable (no connection, or a connection lost in a failover), a message is retried with back-off
for up to five minutes, holding up its partition, before it is dead-lettered. Each dead letter
increments `orders.messages.dead.lettered{topic}`: alert on it. Once the cause is fixed, republish the messages to `payments.events`; the consumer ignores a
message id it has already recorded. Give the DLT the same ACLs as `payments.events` and a retention
long enough to act on.

**Alerts for degraded operation.**

| Metric | Means | Alert when |
|---|---|---|
| `orders.messages.dead.letter.failures{topic}` | A dead letter could not be published; the record is retried and holds up its partition | above 0 |
| `orders.cache.evictions.dropped{reason}` | A paid order may be served stale from the cache until its entry expires (at most 10 minutes) | rising |
| `orders.cache.evictions.pending` | Evictions waiting for Redis | growing for several minutes |
| `orders.cache.eviction.failures`, `orders.cache.errors{operation}` | Redis unavailable; reads fall back to the database | rising |

**Deploying migration V3** (idempotency keys per customer): stop every instance of the previous
version first. The previous version replays keys across customers, so it must not run against the
new schema: no rolling deploy and no application-only rollback after V3 (fix forward).

## Spring Boot rules and what enforces them

Each rule has a guard test or a static rule in this service, and a seeded case in
[`examples/defects/`](examples/defects/) that proves the guard fails on the defect and passes on the
fix.

| Rule | Enforced by | Seeded case |
|---|---|---|
| `@Transactional` and `@Async` methods are not called from their own class | ArchUnit `PROXY_METHODS_ARE_NOT_SELF_INVOKED`; `OrderApiTest.aFailedItemReservesNothing`; `OrderNotifierTest` | `transactional-self-invocation`, `async-self-invocation` |
| A failure rolls back everything, including on checked exceptions | `InventoryImportTest.aMalformedLineImportsNothing` | `checked-exception-no-rollback` |
| No N+1 queries | `OrderQueryCountTest` (Hibernate statistics) | `n-plus-one-order-list` |
| Pagination is capped on the server | `OrderApiTest.listsArePagedAndCapped` | `missing-page-size-cap` |
| Migrations apply to a populated database | `MigrationSafetyTest` (Flyway, real PostgreSQL) | `unsafe-migration` |
| Object-level authorization | `OrderApiTest.aCustomerCannotReadOrCancelAnotherCustomersOrder` | `missing-ownership-check` |
| Tenant isolation | `OrderApiTest.staffOfAnotherTenantCannotSeeTheOrder` | `cross-tenant-read` |
| An idempotency key belongs to one customer: replay never returns another customer's order | `OrderApiTest.anotherCustomersKeyIsANewOrderNotAReplay`, `theSameKeyInAnotherTenantIsANewOrder`, `aReplayNeverReturnsAnotherCustomersOrder` | – |
| Simultaneous requests with one key place one order; the other waits and replays it (201), also when it raced for the last units; a request that waits more than 2 s gets 409 key-in-use, never 500 | `OrderApiTest.simultaneousRequestsWithTheSameKeyPlaceOneOrder`, `aRetryRacingForTheLastUnitsReplaysTheOrder` (hold the row lock so they always overlap), `aRequestWaitingTooLongForItsKeyGets409` | `transactional-self-invocation` |
| Entities never leave the service layer | ArchUnit `API_DOES_NOT_EXPOSE_ENTITIES`; FindSecBugs `ENTITY_LEAK`; serialization test | `entity-exposed-by-api` |
| Configuration is validated at startup | `OrdersPropertiesTest` | `unvalidated-configuration` |
| Async executor is bounded | `TaskExecutionConfigTest.executorIsBounded` | `unbounded-task-queue` |
| Shutdown finishes running and queued async work | `TaskExecutionConfigTest.shutdownCompletesRunningAndQueuedWork` | `shutdown-drops-async-work` |
| Outbound HTTP has connect and read timeouts | `NotificationClientTest.slowServiceTimesOutQuickly` | `missing-http-timeouts` |
| Cache is invalidated on change, after commit, before the response | `OrderApiTest.cancellingReleasesStockAndIsVisibleImmediately`; `OrderCacheTest` (Redis paused during the cancel; a retried cancel clears a stale entry) | `cache-not-evicted` |
| Reads survive a Redis outage (from the database); after a failure, reads skip Redis for `orders.cache.bypass-for` (30 s) | `OrderCacheTest.readsFallBackToTheDatabaseWhileRedisIsDown` (five reads with Redis paused stay under the timeout) | – |
| Payments are recorded during a Redis outage; a failed eviction is retried in the background, not by failing the message | `OrderCacheTest.paymentsKeepFlowingDuringARedisOutageAndTheCacheIsClearedAfterIt`, `aRedeliveredPaymentClearsAStaleEntry` | – |
| A message that can never succeed goes to the dead-letter topic at once, without holding up its partition | `OrderCacheTest.anUnreadablePaymentIsDeadLetteredWithoutHoldingUpTheNextOne`, `KafkaRetryConfigTest` | – |
| Evictions reach Redis even while reads bypass it | `OrderCacheTest.aCancelDuringTheReadBypassStillEvicts` | – |
| Stock rows are locked in SKU order by every writer (place, cancel, import): no deadlock | `OrderApiTest.ordersForTheSameProductsInOppositeOrderDoNotDeadlock`, `aCancelAndAnOrderForTheSameProductsDoNotDeadlock`, `anImportAndAnOrderForTheSameProductsDoNotDeadlock` (each holds a row lock to force the interleaving) | – |
| Consumers are idempotent | `PaymentEventsTest` (real Kafka, duplicate delivery) | `non-idempotent-consumer` |
| Connections are always returned to the pool | `OrderApiTest.statsCanBeReadRepeatedlyWithoutExhaustingThePool`; SpotBugs `ODR_OPEN_DATABASE_RESOURCE` | `connection-leak` |
| Metric tags have bounded values | `OrderMetricsTest` | `high-cardinality-metric` |
| Logs cannot be forged | `StructuredLoggingSafetyTest` (ECS JSON escapes CR/LF) | – |
| Approved SpotBugs exclusions stay narrow | the three `exclusion-*` cases | `exclusion-ei-caller-collection`, `exclusion-ei-unlisted-framework-type`, `exclusion-throws-outside-security` |

Not covered: blocking calls in reactive pipelines (BlockHound). This service is servlet-based, so
the rule does not apply.

Run the cases: `python3 -I scripts/detect_defects.py --project reference/order-service --jobs 1 --write`
from `java-spring-boot/` (needs Docker).
