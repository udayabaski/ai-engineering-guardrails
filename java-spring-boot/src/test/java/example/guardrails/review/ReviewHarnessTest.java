package example.guardrails.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import example.guardrails.SchemaValidator;
import example.guardrails.review.Git.ChangedFile;
import example.guardrails.review.ReviewGate.Decision;
import example.guardrails.review.ReviewPlan.Plan;
import example.guardrails.review.ReviewPlan.Risk;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/** The review harness: classifier, schema, gate decisions, and binding to the exact diff. */
class ReviewHarnessTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final JsonNode REGISTRY = read("guardrails.yaml", true);
  private static final JsonNode SCHEMA = read("docs/review-result.schema.json", false);
  private static final Set<String> POLICIES = Set.of("SEC-001", "PERF-004");

  private static JsonNode read(String file, boolean yaml) {
    try {
      String text = Files.readString(Path.of(file));
      return yaml ? YAMLMapper.builder().build().readTree(text) : JSON.readTree(text);
    } catch (IOException e) {
      throw new IllegalStateException(file, e);
    }
  }

  private static Plan plan(ChangedFile... files) {
    return new ReviewPlan(REGISTRY).classify(List.of(files));
  }

  private static ChangedFile file(String path, String... added) {
    return new ChangedFile(path, List.of(added), added.length);
  }

  // ---- Classifier ----

  /** The general reviewer covers production code in nested modules too, never test code. */
  @Test
  void productionCodeInAnyModuleGetsTheGeneralReviewer() {
    assertThat(plan(file("orders/src/main/java/a/service/Orders.java", "  int x;")).reviewers())
        .containsKey("code-reviewer");
    assertThat(plan(file("src/main/java/a/service/Orders.java", "  int x;")).reviewers())
        .containsKey("code-reviewer");
    assertThat(plan(file("orders/src/test/java/a/service/OrdersTest.java", "  int x;")).reviewers())
        .doesNotContainKey("code-reviewer");
  }

  @Test
  void addedAnnotationsAndPathsSelectReviewers() {
    Plan plan =
        plan(
            file("src/main/java/a/service/OrderService.java", "  @Transactional", "  @Async"),
            file("pom.xml", "<dependency>"));
    assertThat(plan.areas())
        .containsExactly(
            "concurrency", "dependencies", "persistence", "production_code", "spring_proxies");
    // pom.xml is also a gate (the build defines the quality checks): critical, so test-reviewer
    // too; and every src/main change gets code-reviewer.
    assertThat(plan.reviewers())
        .containsOnlyKeys(
            "spring-reviewer",
            "reliability-reviewer",
            "dependency-reviewer",
            "test-reviewer",
            "code-reviewer");
    assertThat(plan.risk()).isEqualTo(Risk.CRITICAL);
    assertThat(plan(file("src/main/java/a/service/OrderService.java", "  @Transactional")).risk())
        .isEqualTo(Risk.MEDIUM);
  }

  @Test
  void securityChangesAreHighRiskAndNeedATestReviewer() {
    Plan plan =
        plan(
            file(
                "src/main/java/a/config/SecurityConfig.java",
                "    .requestMatchers(\"/x\").hasRole(\"ADMIN\")"));
    assertThat(plan.risk()).isEqualTo(Risk.HIGH);
    assertThat(plan.reviewers()).containsKeys("security-reviewer", "test-reviewer");
  }

  @Test
  void docsAndTestCodeAloneNeedNoAiReviewButTestsNeedAHuman() {
    Plan plan =
        plan(
            file("README.md", "@Transactional"),
            file("src/test/java/a/ServiceTest.java", "@Transactional"));
    // Test code is not on the very-low allowlist: weakening a test is a change a human must see.
    assertThat(plan.risk()).isEqualTo(Risk.LOW);
    assertThat(plan.reviewers()).isEmpty();
  }

  /** A change that only removes lines (or renames), as Git.parse reports it. */
  private static final String SERVICE = "src/main/java/a/service/Orders.java";

  /** The areas from docs/routing-evaluation.md, each pinned by a true and a false example. */
  @Nested
  class RoutingRules {
    private Set<String> reviewersFor(ChangedFile file) {
      return plan(file).reviewers().keySet();
    }

    @Test
    void untrustedInputNeedsTheSecurityReviewer() {
      for (String line :
          List.of(
              "    var in = new ObjectInputStream(stream);",
              "    return (Order) in.readObject();",
              "    var factory = DocumentBuilderFactory.newInstance();",
              "    var sax = SAXParserFactory.newInstance();",
              "    var stax = XMLInputFactory.newFactory();",
              "    var xslt = TransformerFactory.newInstance();",
              "    Runtime.getRuntime().exec(cmd);",
              "    var rest = new RestTemplateBuilder().build();",
              "    var target = URI.create(location);",
              "    var connection = url.openConnection();",
              "    var upload = new File(dir, name);",
              "    var statement = connection.createStatement();",
              "    var rows = statement.executeQuery(sql);",
              "    new ProcessBuilder(\"convert\", name).start();",
              "    var client = RestClient.create();",
              "    var http = HttpClient.newHttpClient();",
              "    var template = new RestTemplate();",
              "    var url = new URL(target);",
              "    Path file = Paths.get(base, name);",
              "    jdbc.queryForList(\"SELECT * FROM orders WHERE name = '\" + name + \"'\");",
              "    String q = \"update orders set status = '\" + status;")) {
        Plan plan = plan(file(SERVICE, line));
        assertThat(plan.areas()).as(line).contains("untrusted_input");
        assertThat(plan.reviewers()).as(line).containsKey("security-reviewer");
        assertThat(plan.risk()).as(line).isEqualTo(Risk.MEDIUM);
      }
    }

    /** Words that only look like a sink: messages, exception types, parameterised queries. */
    @Test
    void messagesExceptionTypesAndBoundQueriesAreNotUntrustedInput() {
      for (String line :
          List.of(
              "    log.info(\"Update failed for {}\", id);",
              "    throw new IllegalStateException(\"Delete not allowed\");",
              "    log.warn(\"Update failed for \" + id);",
              "  @Query(\"select o from Order o where o.id = :id\")",
              "  } catch (HttpClientErrorException e) {",
              "    throw new RestClientException(\"x\");",
              "    WebClientResponseException failure = null;")) {
        assertThat(plan(file(SERVICE, line)).areas()).as(line).doesNotContain("untrusted_input");
      }
    }

    @Test
    void resilienceNeedsTheReliabilityReviewer() {
      for (String line :
          List.of(
              "    } catch (IOException e) {",
              "    int retries = 3;",
              "    client.setReadTimeout(1000);",
              "    Thread.sleep(backoff);",
              "    try (var reader = new BufferedReader(new FileReader(path))) {",
              "    Files.lines(path).count();",
              "    var connection = dataSource.getConnection();")) {
        Plan plan = plan(file(SERVICE, line));
        assertThat(plan.areas()).as(line).contains("resilience");
        assertThat(plan.reviewers()).as(line).containsKey("reliability-reviewer");
      }
    }

    @Test
    void springProxiesNeedTheSpringReviewer() {
      for (String line :
          List.of(
              "  @Async",
              "  @Cacheable(\"orders\")",
              "  @CacheEvict(\"orders\")",
              "  @CachePut(\"orders\")",
              "  @Transactional",
              "  @TransactionalEventListener",
              "  @EventListener",
              "  @Retryable")) {
        Plan plan = plan(file(SERVICE, line));
        assertThat(plan.areas()).as(line).contains("spring_proxies");
        assertThat(plan.reviewers()).as(line).containsKey("spring-reviewer");
      }
    }

    @Test
    void aControllerAlsoNeedsTheSecurityReviewer() {
      assertThat(reviewersFor(file("src/main/java/a/api/ReceiptController.java", "  int x;")))
          .contains("security-reviewer", "architecture-reviewer");
    }

    @Test
    void executorQueuesAndPoolsAreConcurrency() {
      for (String line :
          List.of(
              "    executor.setCorePoolSize(4);",
              "    executor.setMaxPoolSize(8);",
              "spring.task.execution.pool.max-size=16",
              "spring.task.execution.pool.queue-capacity=100",
              "    BlockingQueue<Runnable> queue;",
              "    TaskExecutor executor;")) {
        String path =
            line.startsWith("spring.") ? "src/main/resources/application.properties" : SERVICE;
        assertThat(plan(file(path, line)).areas()).as(line).contains("concurrency");
      }
    }

    @Test
    void metricsAndMigrationsAreOperations() {
      assertThat(plan(file(SERVICE, "    Counter.builder(\"orders.placed\")")).areas())
          .contains("operations");
      assertThat(reviewersFor(file("src/main/resources/db/migration/V7__orders.sql", "alter x;")))
          .contains("operations-reviewer");
    }

    @Test
    void pageRequestsArePerformance() {
      for (String line :
          List.of("    PageRequest.of(page, size)", "    int pageSize = request.size();")) {
        assertThat(plan(file(SERVICE, line)).areas()).as(line).contains("performance");
      }
    }

    /**
     * Ordinary code stays low (one human approval); the only AI reviewer it gets is the general one
     * every production change gets.
     */
    @Test
    void plainCodeIsStillLowWithOnlyTheGeneralReviewer() {
      Plan plan =
          plan(
              file(
                  SERVICE,
                  "    Duration wait = Duration.ofSeconds(2);",
                  "    builder.tag(\"region\", region);",
                  "    return orders.stream().map(Order::total).toList();"));
      assertThat(plan.risk()).isEqualTo(Risk.LOW);
      assertThat(plan.reviewers()).containsOnlyKeys("code-reviewer");
    }
  }

  private static ChangedFile removed(String path, String... lines) {
    return new ChangedFile(path, path, List.of(), List.of(lines), lines.length);
  }

  @Test
  void removingAnAuthorizationCheckNeedsTheSecurityReviewer() {
    Plan plan =
        plan(
            removed(
                "src/main/java/a/service/OrderService.java",
                "    if (!user.canSee(order.customerId())) {",
                "  @PreAuthorize(\"hasRole('ADMIN')\")"));
    assertThat(plan.areas()).contains("authorization");
    assertThat(plan.reviewers()).containsKey("security-reviewer");
    assertThat(plan.reviewers().get("security-reviewer")).anyMatch(r -> r.contains("removes"));
  }

  @Test
  void removingATransactionBoundaryNeedsPersistenceReviewers() {
    Plan plan = plan(removed("src/main/java/a/service/OrderService.java", "  @Transactional"));
    assertThat(plan.areas()).contains("persistence");
    assertThat(plan.reviewers()).containsKeys("spring-reviewer", "reliability-reviewer");
  }

  @Test
  void aChangeToAHighRiskPathIsHighRiskOnItsOwn() {
    // A body change in an existing controller: no trigger content, only the critical path.
    Plan plan =
        plan(
            new ChangedFile(
                "src/main/java/a/api/OrderController.java",
                "src/main/java/a/api/OrderController.java",
                List.of("    return service.get(user, id);"),
                List.of("    return service.find(id);"),
                2));
    assertThat(plan.risk()).isEqualTo(Risk.HIGH);
    assertThat(plan.reviewers()).containsKeys("architecture-reviewer", "test-reviewer");
  }

  @Test
  void highRiskPathsCoverNestedProjects() {
    Plan plan =
        plan(
            file(
                "reference/order-service/src/main/java/example/orders/api/OrderController.java",
                "    return service.get(user, id);"),
            file(
                "reference/order-service/src/main/resources/db/migration/V9__x.sql",
                "alter table orders add column note varchar(200);"));
    assertThat(plan.risk()).isEqualTo(Risk.HIGH);
    assertThat(plan.areas()).contains("public_api", "persistence");
  }

  @Test
  void aLargeChangeIsHighRiskEvenWithoutATrigger() {
    String[] lines = new String[401];
    java.util.Arrays.fill(lines, "    int x = 1;");
    Plan plan = plan(file("src/main/java/a/util/Numbers.java", lines));
    assertThat(plan.risk()).isEqualTo(Risk.HIGH);
    assertThat(plan.reviewers()).containsKey("test-reviewer");
  }

  @Test
  void aRenamedSecurityClassStillMatchesItsOldName() {
    Plan plan =
        plan(
            new ChangedFile(
                "src/main/java/a/config/WebConfig.java",
                "src/main/java/a/config/SecurityConfig.java",
                List.of(),
                List.of(),
                0));
    assertThat(plan.areas()).contains("authorization");
    assertThat(plan.risk()).isEqualTo(Risk.HIGH);
  }

  @Test
  void parseKeepsRemovedLinesAndTheNameBeforeARename() {
    String diff =
        """
        diff --git a/src/main/java/a/config/SecurityConfig.java b/src/main/java/a/config/WebConfig.java
        similarity index 90%
        rename from src/main/java/a/config/SecurityConfig.java
        rename to src/main/java/a/config/WebConfig.java
        --- a/src/main/java/a/config/SecurityConfig.java
        +++ b/src/main/java/a/config/WebConfig.java
        @@ -1,2 +1,1 @@
        -  @PreAuthorize("hasRole('ADMIN')")
         class X {}
        """;
    ChangedFile file = Git.parse(diff).getFirst();
    assertThat(file.path()).isEqualTo("src/main/java/a/config/WebConfig.java");
    assertThat(file.previousPath()).isEqualTo("src/main/java/a/config/SecurityConfig.java");
    assertThat(file.removedLines()).containsExactly("  @PreAuthorize(\"hasRole('ADMIN')\")");
    assertThat(file.changedLines()).isEqualTo(1);
  }

  @Test
  void aSecurityFileMovedOutOfProductionUnchangedNeedsTheSecurityReviewer() {
    // Git.diff uses --no-renames, so a move is a whole-file delete plus a whole-file add.
    String diff =
        """
        diff --git a/src/main/java/a/web/TenantFilter.java b/src/main/java/a/web/TenantFilter.java
        deleted file mode 100644
        index 1111111..0000000
        --- a/src/main/java/a/web/TenantFilter.java
        +++ /dev/null
        @@ -1,3 +0,0 @@
        -class TenantFilter {
        -  @PreAuthorize("hasRole('ADMIN')") void check() {}
        -}
        diff --git a/src/test/java/a/web/TenantFilter.java b/src/test/java/a/web/TenantFilter.java
        new file mode 100644
        index 0000000..1111111
        --- /dev/null
        +++ b/src/test/java/a/web/TenantFilter.java
        @@ -0,0 +1,3 @@
        +class TenantFilter {
        +  @PreAuthorize("hasRole('ADMIN')") void check() {}
        +}
        """;
    List<ChangedFile> files = Git.parse(diff);
    assertThat(files)
        .extracting(ChangedFile::path)
        .containsExactly(
            "src/main/java/a/web/TenantFilter.java", "src/test/java/a/web/TenantFilter.java");
    Plan plan = new ReviewPlan(REGISTRY).classify(files);
    assertThat(plan.reviewers()).containsKey("security-reviewer");
  }

  @Test
  void gitReportsAMoveAsADeletionSoItsContentIsClassified(@TempDir Path repo) throws Exception {
    Git git = new Git(repo);
    assumeTrue(gitAvailable(git), "git is required");
    Path filter = repo.resolve("src/main/java/a/web/TenantFilter.java");
    Files.createDirectories(filter.getParent());
    Files.writeString(
        filter, "class TenantFilter {\n  @PreAuthorize(\"hasRole('ADMIN')\") void check() {}\n}\n");
    git.run("init", "-q", "-b", "main");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "base");
    git.run("checkout", "-q", "-b", "feature");
    Files.createDirectories(repo.resolve("src/test/java/a/web"));
    git.run("mv", "src/main/java/a/web/TenantFilter.java", "src/test/java/a/web/TenantFilter.java");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "move");

    Plan plan = new ReviewPlan(REGISTRY).classify(Git.parse(git.diff(git.mergeBase("main"))));

    assertThat(plan.reviewers()).containsKey("security-reviewer");
  }

  @Test
  void gitattributesCannotHideAFilesContent(@TempDir Path repo) throws Exception {
    Git git = new Git(repo);
    assumeTrue(gitAvailable(git), "git is required");
    Path filter = repo.resolve("src/main/java/a/web/TenantFilter.java");
    Files.createDirectories(filter.getParent());
    Files.writeString(filter, "class TenantFilter {\n}\n");
    git.run("init", "-q", "-b", "main");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "base");
    git.run("checkout", "-q", "-b", "feature");
    Files.writeString(repo.resolve(".gitattributes"), "*.java binary\n");
    Files.writeString(
        filter, "class TenantFilter {\n  @PreAuthorize(\"permitAll()\") void check() {}\n}\n");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "hide");

    Plan plan = new ReviewPlan(REGISTRY).classify(Git.parse(git.diff(git.mergeBase("main"))));

    assertThat(plan.reviewers()).containsKey("security-reviewer");
  }

  @Test
  void parseKeepsContentThatLooksLikeAHeaderAndQuotedNames() {
    String diff =
        """
        diff --git a/db/V4__x.sql b/db/V4__x.sql
        --- a/db/V4__x.sql
        +++ b/db/V4__x.sql
        @@ -1,2 +1,2 @@
        --- tenant isolation: keep the row filter
        +++ counter
         select 1;
        diff --git "a/src/main/java/a/config/z b/Security\\tConfig.java" "b/src/main/java/a/config/z b/Security\\tConfig.java"
        --- "a/src/main/java/a/config/z b/Security\\tConfig.java"
        +++ "b/src/main/java/a/config/z b/Security\\tConfig.java"
        @@ -1 +1 @@
        -a
        +b
        """;
    List<ChangedFile> files = Git.parse(diff);
    assertThat(files.getFirst().removedLines())
        .containsExactly("-- tenant isolation: keep the row filter");
    assertThat(files.getFirst().addedLines()).containsExactly("++ counter");
    assertThat(files.get(1).path())
        .as("git's quoting undone: \\t in the quoted name is a TAB in the file's name")
        .isEqualTo("src/main/java/a/config/z b/Security\tConfig.java");
    assertThat(files.get(1).changedLines()).isEqualTo(2);
  }

  // ---- Schema ----

  private static ObjectNode review(String reviewer, String decision) {
    ObjectNode review = JSON.createObjectNode();
    review.put("reviewer", reviewer).put("status", "completed").put("decision", decision);
    review.putArray("findings");
    review.putArray("unverified_areas");
    return review;
  }

  private static ObjectNode finding(
      ObjectNode review, String severity, String status, String evidence) {
    ObjectNode f = review.withArray("findings").addObject();
    f.put("policy_id", "SEC-001").put("severity", severity).put("confidence", "HIGH");
    f.put("file", "OrderController.java").put("line", 42).put("category", "OBJECT_AUTHORIZATION");
    f.put("description", "Customer B reads customer A's order by id");
    ObjectNode verification =
        f.putObject("verification").put("type", "integration-test").put("status", status);
    if (evidence != null) {
      verification.put("evidence", evidence);
    }
    return f;
  }

  @Test
  void schemaAcceptsAValidReviewAndRejectsMalformedOnes() {
    ObjectNode valid = review("security-reviewer", "CHANGES_REQUIRED");
    finding(valid, "HIGH", "required", null);
    assertThat(SchemaValidator.validate(SCHEMA, valid)).isEmpty();

    ObjectNode bad = review("security-reviewer", "LGTM");
    finding(bad, "SEVERE", "required", null).put("extra", true);
    bad.remove("unverified_areas");
    assertThat(SchemaValidator.validate(SCHEMA, bad))
        .anyMatch(e -> e.contains("$.decision"))
        .anyMatch(e -> e.contains("severity"))
        .anyMatch(e -> e.contains("extra is not allowed"))
        .anyMatch(e -> e.contains("unverified_areas is required"));
  }

  // ---- Gate ----

  /** The finding key used by finding(...): what a maintainer approves for a set-aside finding. */
  private static final String FINDING_KEY = "OrderController.java:42 OBJECT_AUTHORIZATION";

  /**
   * {@code approved}: a maintainer approved, for the current diff, the security reviewer's
   * escalation and the set-aside finding. Evidence holds only for OrderApiTest.
   */
  private static Decision gate(Plan plan, Map<String, JsonNode> reviews, boolean approved) {
    return gate(
        plan,
        reviews,
        approved
            ? Set.of(Approvals.escalation("security-reviewer"), Approvals.finding(FINDING_KEY))
            : Set.of());
  }

  private static Decision gate(Plan plan, Map<String, JsonNode> reviews, Set<String> approvals) {
    return ReviewGate.decide(
        plan,
        reviews,
        "sha256:current",
        SCHEMA,
        POLICIES,
        evidence ->
            evidence.startsWith("OrderApiTest")
                ? Optional.empty()
                : Optional.of("no test class " + evidence),
        approvals);
  }

  private static ObjectNode bound(ObjectNode review, String fingerprint) {
    review
        .putObject("binding")
        .put("commit", "abc1234")
        .put("base", "def5678")
        .put("diff_fingerprint", fingerprint)
        .put("recorded_at", "2026-11-28T00:00:00Z");
    return review;
  }

  private static final Plan SECURITY =
      new Plan(Risk.HIGH, List.of("authorization"), Map.of("security-reviewer", List.of("reason")));

  @Test
  void missingStaleOrIncompleteReviewsBlock() {
    assertThat(gate(SECURITY, Map.of(), false).problems())
        .singleElement()
        .asString()
        .contains("missing");
    ObjectNode stale = bound(review("security-reviewer", "APPROVED"), "sha256:older");
    assertThat(gate(SECURITY, Map.of("security-reviewer", stale), false).problems())
        .singleElement()
        .asString()
        .contains("stale");
    ObjectNode incomplete =
        bound(review("security-reviewer", "APPROVED"), "sha256:current")
            .put("status", "incomplete");
    assertThat(gate(SECURITY, Map.of("security-reviewer", incomplete), false).problems())
        .singleElement()
        .asString()
        .contains("incomplete");
  }

  @Test
  void unverifiedHighFindingsBlockUntilATestProvesTheFix() {
    ObjectNode open = bound(review("security-reviewer", "CHANGES_REQUIRED"), "sha256:current");
    finding(open, "HIGH", "required", null);
    assertThat(gate(SECURITY, Map.of("security-reviewer", open), false).passed()).isFalse();

    ObjectNode fabricated = bound(review("security-reviewer", "APPROVED"), "sha256:current");
    finding(fabricated, "HIGH", "passed", "NoSuchTest");
    assertThat(gate(SECURITY, Map.of("security-reviewer", fabricated), false).problems())
        .singleElement()
        .asString()
        .contains("does not hold on this commit: no test class NoSuchTest");

    ObjectNode proven = bound(review("security-reviewer", "APPROVED"), "sha256:current");
    finding(proven, "HIGH", "passed", "OrderApiTest#aCustomerCannotReadAnotherCustomersOrder");
    assertThat(gate(SECURITY, Map.of("security-reviewer", proven), false).passed()).isTrue();
  }

  @Test
  void escalationNeedsAHumanAndUnknownPoliciesAreRejected() {
    ObjectNode escalated = bound(review("security-reviewer", "ESCALATE"), "sha256:current");
    assertThat(gate(SECURITY, Map.of("security-reviewer", escalated), false).passed()).isFalse();
    assertThat(gate(SECURITY, Map.of("security-reviewer", escalated), true).passed()).isTrue();

    ObjectNode unknown = bound(review("security-reviewer", "APPROVED"), "sha256:current");
    finding(unknown, "LOW", "not-applicable", null).put("policy_id", "SEC-999");
    assertThat(gate(SECURITY, Map.of("security-reviewer", unknown), false).problems())
        .singleElement()
        .asString()
        .contains("SEC-999");
  }

  @Test
  void changesRequestedBlockEvenWithoutFindings() {
    ObjectNode rejected = bound(review("security-reviewer", "CHANGES_REQUIRED"), "sha256:current");
    assertThat(gate(SECURITY, Map.of("security-reviewer", rejected), false).problems())
        .singleElement()
        .asString()
        .contains("requested changes");
    assertThat(gate(SECURITY, Map.of("security-reviewer", rejected), true).passed()).isFalse();
  }

  @Test
  void aReviewFiledUnderAnotherReviewersNameIsRejected() {
    ObjectNode impostor = bound(review("test-reviewer", "APPROVED"), "sha256:current");
    assertThat(gate(SECURITY, Map.of("security-reviewer", impostor), false).problems())
        .singleElement()
        .asString()
        .contains("written by test-reviewer");
    assertThat(gate(SECURITY, Map.of("security-reviewer", impostor), true).passed()).isFalse();
  }

  @Test
  void aHighFindingSetAsideAsNotApplicableNeedsAHuman() {
    for (String severity : List.of("HIGH", "CRITICAL")) {
      ObjectNode setAside = bound(review("security-reviewer", "APPROVED"), "sha256:current");
      finding(setAside, severity, "not-applicable", null);
      assertThat(gate(SECURITY, Map.of("security-reviewer", setAside), false).problems())
          .as(severity)
          .singleElement()
          .asString()
          .contains("/approve-review sha256:current finding " + FINDING_KEY);
      assertThat(gate(SECURITY, Map.of("security-reviewer", setAside), true).passed())
          .as(severity)
          .isTrue();
    }
    ObjectNode medium = bound(review("security-reviewer", "APPROVED"), "sha256:current");
    finding(medium, "MEDIUM", "not-applicable", null);
    assertThat(gate(SECURITY, Map.of("security-reviewer", medium), false).passed()).isTrue();
  }

  @Test
  void anApprovalCountsOnlyForTheDiffItNames() {
    String other = "sha256:" + "0".repeat(64);
    String current = "sha256:" + "1".repeat(64);
    String comments =
        "{\"author\":\"maintainer\",\"body\":\"/approve-review "
            + other
            + " escalation security-reviewer\"}\n"
            + "{\"author\":\"maintainer\",\"body\":\"Accepted.\\n/approve-review "
            + current
            + " finding OrderController.java:42   OBJECT_AUTHORIZATION\\nreason: documented\"}\n";

    assertThat(Approvals.parse(comments, current, "author").keySet())
        .containsExactly(Approvals.finding(FINDING_KEY));
    assertThat(Approvals.parse(comments, other, "author"))
        .containsExactly(Map.entry(Approvals.escalation("security-reviewer"), "maintainer"));
  }

  @Test
  void onlyAnUneditedApprovalByAnotherPersonCounts() {
    String fp = "sha256:" + "1".repeat(64);
    String line = Approvals.comment(fp, Approvals.escalation("security-reviewer"));
    String comments =
        String.join(
            "\n",
            comment("Author", line, "2026-11-28T00:00:00Z", "2026-11-28T00:00:00Z"),
            comment("dependabot[bot]", line, "2026-11-28T00:00:00Z", "2026-11-28T00:00:00Z"),
            comment("maintainer", line, "2026-11-28T00:00:00Z", "2026-11-29T00:00:00Z"),
            comment("", line, "2026-11-28T00:00:00Z", "2026-11-28T00:00:00Z"),
            "{not json",
            comment("maintainer", "> " + line, "2026-11-28T00:00:00Z", "2026-11-28T00:00:00Z"));

    // the pull request author (any case), a bot, an edited comment, no author, a quoted reply
    assertThat(Approvals.parse(comments, fp, "author")).isEmpty();
    assertThat(
            Approvals.parse(
                comment(
                    "maintainer", line + "\r\n", "2026-11-28T00:00:00Z", "2026-11-28T00:00:00Z"),
                fp,
                "author"))
        .containsExactly(Map.entry(Approvals.escalation("security-reviewer"), "maintainer"));
  }

  @Test
  void theLineTheGatePrintsIsTheLineItAccepts() {
    String fp = "sha256:" + "2".repeat(64);
    for (String key :
        List.of(Approvals.escalation("security-reviewer"), Approvals.finding(FINDING_KEY))) {
      String body = "Looked at it.\n" + Approvals.comment(fp, key);
      assertThat(
              Approvals.parse(
                  comment("maintainer", body, "2026-11-28T00:00:00Z", "2026-11-28T00:00:00Z"),
                  fp,
                  "author"))
          .containsOnlyKeys(key);
    }
  }

  private static String comment(String author, String body, String created, String updated) {
    ObjectNode c = JSON.createObjectNode();
    c.put("author", author).put("body", body).put("created_at", created).put("updated_at", updated);
    return c.toString();
  }

  @Test
  void theGateNamesTheExactApprovalToPost() {
    ObjectNode escalated = bound(review("security-reviewer", "ESCALATE"), "sha256:current");
    assertThat(gate(SECURITY, Map.of("security-reviewer", escalated), Set.of()).problems())
        .singleElement()
        .asString()
        .contains("/approve-review sha256:current escalation security-reviewer");
    // An approval of another kind (a finding) does not resolve the escalation.
    assertThat(
            gate(
                    SECURITY,
                    Map.of("security-reviewer", escalated),
                    Set.of(Approvals.finding(FINDING_KEY)))
                .passed())
        .isFalse();
  }

  @Test
  void duplicateFindingsFromDifferentReviewersAreMerged() {
    Plan two =
        new Plan(
            Risk.HIGH,
            List.of(),
            Map.of("security-reviewer", List.of(), "test-reviewer", List.of()));
    ObjectNode a = bound(review("security-reviewer", "APPROVED"), "sha256:current");
    finding(a, "MEDIUM", "not-applicable", null);
    ObjectNode b = bound(review("test-reviewer", "APPROVED"), "sha256:current");
    finding(b, "HIGH", "passed", "OrderApiTest");
    Decision decision = gate(two, Map.of("security-reviewer", a, "test-reviewer", b), false);
    assertThat(decision.passed()).isTrue();
    assertThat(decision.findings())
        .singleElement()
        .asString()
        .contains("security-reviewer")
        .contains("test-reviewer");
  }

  // ---- End to end: a review is bound to the exact diff ----

  @Test
  void aReviewStopsCountingWhenTheCodeChanges(@TempDir Path repo) throws Exception {
    Git git = new Git(repo);
    assumeTrue(gitAvailable(git), "git is required");
    Files.createDirectories(repo.resolve("docs"));
    Files.copy(Path.of("guardrails.yaml"), repo.resolve("guardrails.yaml"));
    Files.copy(
        Path.of("docs/review-result.schema.json"), repo.resolve("docs/review-result.schema.json"));
    Path service = repo.resolve("src/main/java/a/service/Orders.java");
    Files.createDirectories(service.getParent());
    Files.writeString(service, "class Orders {}\n");
    git.run("init", "-q", "-b", "main");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "base");
    git.run("checkout", "-q", "-b", "feature");
    commit(git, service, "class Orders {\n  @Transactional void place() {}\n}\n");

    String[] gate = {"gate", "--base", "main"};
    ReviewCli.Env env = env(repo, (p, tests, reports, log, timeout) -> {}, "");
    assertThat(ReviewCli.run(repo, gate, empty(), env)).as("no reviews yet").isEqualTo(1);
    for (String reviewer : List.of("spring-reviewer", "reliability-reviewer", "code-reviewer")) {
      assertThat(
              ReviewCli.run(
                  repo,
                  new String[] {"record", "--reviewer", reviewer, "--base", "main"},
                  json(review(reviewer, "APPROVED")),
                  env))
          .isZero();
    }
    assertThat(ReviewCli.run(repo, gate, empty(), env)).as("reviewed").isZero();

    commit(git, service, "class Orders {\n  @Transactional void place() { cancel(); }\n}\n");
    assertThat(ReviewCli.run(repo, gate, empty(), env))
        .as("code changed after review")
        .isEqualTo(1);
  }

  /**
   * Lowering a floor in pom.xml and guardrails.yaml together passes every test; the gate compares
   * the registry with the merge base and blocks, however the reviews decide, until a maintainer
   * approves each lowered floor for this diff. Also in a project in a subdirectory (a monorepo).
   */
  @ParameterizedTest
  @ValueSource(strings = {"", "services/orders"})
  void aLoweredQualityFloorBlocksUntilAMaintainerApprovesIt(String subdirectory, @TempDir Path root)
      throws Exception {
    Git rootGit = new Git(root);
    assumeTrue(gitAvailable(rootGit), "git is required");
    Path repo = subdirectory.isEmpty() ? root : root.resolve(subdirectory);
    Files.createDirectories(repo.resolve("docs"));
    Path registry = repo.resolve("guardrails.yaml");
    Files.copy(Path.of("guardrails.yaml"), registry);
    Files.copy(
        Path.of("docs/review-result.schema.json"), repo.resolve("docs/review-result.schema.json"));
    rootGit.run("init", "-q", "-b", "main");
    rootGit.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
    rootGit.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "base");
    rootGit.run("checkout", "-q", "-b", "feature");
    Git git = new Git(repo);
    String yaml = Files.readString(registry);
    String lowered =
        yaml.replaceFirst("(?m)^(    branch: )\\d+$", "$150")
            .replaceFirst("(?m)^(    line: )\\d+$", "$160");
    assertThat(lowered)
        .as("the registry has line and branch floors to lower")
        .doesNotContain("    branch: 70")
        .contains("    branch: 50", "    line: 60");
    commit(git, registry, lowered);

    ReviewCli.Env env = env(repo, (p, tests, reports, log, timeout) -> {}, "");
    Plan plan =
        new ReviewPlan(ReviewCli.registry(repo))
            .classify(Git.parse(git.diff(git.mergeBase("main"))));
    for (String reviewer : plan.reviewers().keySet()) {
      assertThat(
              ReviewCli.run(
                  repo,
                  new String[] {"record", "--reviewer", reviewer, "--base", "main"},
                  json(review(reviewer, "APPROVED")),
                  env))
          .isZero();
    }
    String fingerprint = Git.fingerprint(git.diff(git.mergeBase("main")));
    String[] gate = {"gate", "--base", "main"};
    String branch = floorApproval(fingerprint, "quality.coverage.branch");
    String line = floorApproval(fingerprint, "quality.coverage.line");

    assertThat(ReviewCli.run(repo, gate, empty(), env))
        .as("every reviewer approved, but two floors went down")
        .isEqualTo(1);
    assertThat(ReviewCli.run(repo, gate, empty(), env(repo, (p, t, r, l, d) -> {}, branch)))
        .as("one lowered floor approved, the other not")
        .isEqualTo(1);
    String both = branch + "\n" + line;
    assertThat(
            ReviewCli.run(
                repo,
                gate,
                empty(),
                env(
                    repo,
                    (p, t, r, l, d) -> {},
                    both.replace(fingerprint, "sha256:" + "0".repeat(64)))))
        .as("the approvals name another diff")
        .isEqualTo(1);
    assertThat(ReviewCli.run(repo, gate, empty(), env(repo, (p, t, r, l, d) -> {}, both)))
        .as("a maintainer approved lowering each floor for this diff")
        .isZero();
  }

  /** The base registry decides the floors: one that does not parse fails the gate, closed. */
  @Test
  void anUnreadableBaseRegistryFailsTheGate(@TempDir Path repo) throws Exception {
    Git git = new Git(repo);
    assumeTrue(gitAvailable(git), "git is required");
    Files.createDirectories(repo.resolve("docs"));
    Path registry = repo.resolve("guardrails.yaml");
    Files.writeString(registry, "quality: [unclosed\n");
    Files.copy(
        Path.of("docs/review-result.schema.json"), repo.resolve("docs/review-result.schema.json"));
    git.run("init", "-q", "-b", "main");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "base");
    git.run("checkout", "-q", "-b", "feature");
    commit(git, registry, Files.readString(Path.of("guardrails.yaml")));

    assertThatThrownBy(() ->
            ReviewCli.run(
                repo,
                new String[] {"gate", "--base", "main"},
                empty(),
                env(repo, (p, t, r, l, d) -> {}, "")))
        .isInstanceOf(RuntimeException.class);
  }

  private static String floorApproval(String fingerprint, String floor) {
    return comment(
        "maintainer",
        Approvals.comment(fingerprint, Approvals.floor(floor)),
        "2026-11-28T00:00:00Z",
        "2026-11-28T00:00:00Z");
  }

  @Test
  void thePolicyCommandChecksTheRouteAndHonoursTheMode(@TempDir Path repo) throws Exception {
    Git git = new Git(repo);
    assumeTrue(gitAvailable(git), "git is required");
    Files.createDirectories(repo.resolve("docs"));
    Files.writeString(
        repo.resolve("guardrails.yaml"),
        Files.readString(Path.of("guardrails.yaml"))
            .replaceAll("(?m)^  policy_mode: \\w+$", "  policy_mode: enforce"));
    Path service = repo.resolve("src/main/java/a/service/Orders.java");
    Files.createDirectories(service.getParent());
    Files.writeString(service, "class Orders {}\n");
    git.run("init", "-q", "-b", "main");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "base");
    git.run("checkout", "-q", "-b", "feature");
    commit(git, service, "class Orders {\n  @Transactional void place() {}\n}\n"); // medium
    String head = git.head();
    String approval =
        "{\"author\":\"lead\",\"state\":\"APPROVED\",\"commit_id\":\""
            + head
            + "\",\"role\":\"admin\"}\n";
    String[] policy = {"policy", "--base", "main"};

    assertThat(ReviewCli.run(repo, policy, empty(), policyEnv(repo, "", "")))
        .as("enforce, no approval")
        .isEqualTo(1);
    assertThat(ReviewCli.run(repo, policy, empty(), policyEnv(repo, approval, "")))
        .as("enforce, an approval of HEAD (head taken from git)")
        .isZero();
    assertThat(
            ReviewCli.run(
                repo,
                new String[] {"policy", "--base", "main", "--suggest", "critical"},
                empty(),
                policyEnv(repo, approval, "")))
        .as("a suggestion raises medium to critical: two approvals and a proposal")
        .isEqualTo(1);
    assertThat(
            ReviewCli.run(
                repo,
                new String[] {"policy", "--base", "main", "--suggest", "very_low"},
                empty(),
                policyEnv(repo, "", "")))
        .as("a lower suggestion cannot waive the approval")
        .isEqualTo(1);
    assertThat(
            ReviewCli.run(
                repo,
                new String[] {"plan", "--base", "main", "--suggest", "bogus"},
                empty(),
                policyEnv(repo, "", "")))
        .as("an unknown tier is a usage error")
        .isEqualTo(2);

    // Advisory mode reports and passes.
    Files.writeString(
        repo.resolve("guardrails.yaml"),
        Files.readString(repo.resolve("guardrails.yaml"))
            .replace("policy_mode: enforce", "policy_mode: advisory"));
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qam", "mode");
    assertThat(ReviewCli.run(repo, policy, empty(), policyEnv(repo, "", ""))).isZero();
  }

  /**
   * In CI the policy runs from the base commit (--project names the pull request's): the base's
   * tiers and policy_mode decide, while the design proposal must exist in the pull request.
   */
  @Test
  void theBaseRegistryDecidesThePullRequestsPolicy(@TempDir Path dir) throws Exception {
    Path trusted = Files.createDirectories(dir.resolve("trusted"));
    Path pr = Files.createDirectories(dir.resolve("pr"));
    Git git = new Git(pr);
    assumeTrue(gitAvailable(git), "git is required");
    // The pull request's own registry advises, whatever this project's guardrails.yaml says.
    String registry =
        Files.readString(Path.of("guardrails.yaml"))
            .replaceAll("(?m)^  policy_mode: \\w+$", "  policy_mode: advisory");
    assertThat(registry).contains("  policy_mode: advisory");
    Files.writeString(
        trusted.resolve("guardrails.yaml"),
        registry.replace("policy_mode: advisory", "policy_mode: enforce"));
    Files.writeString(pr.resolve("guardrails.yaml"), registry);
    Path service = pr.resolve("src/main/java/a/service/Orders.java");
    Files.createDirectories(service.getParent());
    Files.writeString(service, "class Orders {}\n");
    git.run("init", "-q", "-b", "main");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "base");
    git.run("checkout", "-q", "-b", "feature");
    Files.createDirectories(pr.resolve("docs/proposals"));
    Files.writeString(pr.resolve("docs/proposals/p.md"), RiskPolicyTest.DesignProposal.COMPLETE);
    commit(git, service, "class Orders {\n  @Transactional void place() {}\n}\n");
    String head = git.head();
    String two =
        "{\"author\":\"lead\",\"state\":\"APPROVED\",\"commit_id\":\""
            + head
            + "\",\"role\":\"admin\"}\n{\"author\":\"peer\",\"state\":\"APPROVED\",\"commit_id\":\""
            + head
            + "\",\"role\":\"write\"}\n";
    String[] fromBase = {"policy", "--base", "main", "--project", pr.toString()};
    String[] critical = {
      "policy", "--base", "main", "--project", pr.toString(), "--suggest", "critical"
    };

    assertThat(ReviewCli.run(trusted, fromBase, empty(), policyEnv(trusted, "", "")))
        .as("the base enforces, whatever the pull request's registry says")
        .isEqualTo(1);
    assertThat(
            ReviewCli.run(
                pr, new String[] {"policy", "--base", "main"}, empty(), policyEnv(pr, "", "")))
        .as("the pull request's own registry would only advise")
        .isZero();
    assertThat(
            ReviewCli.run(
                trusted, critical, empty(), policyEnv(trusted, two, "docs/proposals/p.md")))
        .as("the proposal exists in the pull request's tree, not the base's")
        .isZero();
    assertThat(
            ReviewCli.run(
                trusted, critical, empty(), policyEnv(trusted, two, "docs/proposals/missing.md")))
        .as("a proposal the pull request does not have")
        .isEqualTo(1);
  }

  private static ReviewCli.Env policyEnv(Path repo, String reviews, String description) {
    return new ReviewCli.Env(
        (p, t, r, l, d) -> {},
        "",
        "author",
        Duration.ofMinutes(20),
        repo.resolve("target/logs"),
        reviews,
        description,
        "");
  }

  @Test
  void theGateRunsCitedEvidenceAndReadsApprovalsForThisDiff(@TempDir Path repo) throws Exception {
    Git git = new Git(repo);
    assumeTrue(gitAvailable(git), "git is required");
    Files.createDirectories(repo.resolve("docs"));
    Files.copy(Path.of("guardrails.yaml"), repo.resolve("guardrails.yaml"));
    Files.copy(
        Path.of("docs/review-result.schema.json"), repo.resolve("docs/review-result.schema.json"));
    Path test = repo.resolve("src/test/java/a/service/OrdersTest.java");
    Files.createDirectories(test.getParent());
    Files.writeString(test, "class OrdersTest {}\n");
    Path service = repo.resolve("src/main/java/a/service/Orders.java");
    Files.createDirectories(service.getParent());
    Files.writeString(service, "class Orders {}\n");
    git.run("init", "-q", "-b", "main");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "base");
    git.run("checkout", "-q", "-b", "feature");
    commit(git, service, "class Orders {\n  @Transactional void place() {}\n}\n");
    String fingerprint = Git.fingerprint(git.diff(git.mergeBase("main")));

    ObjectNode spring = review("spring-reviewer", "APPROVED");
    finding(spring, "HIGH", "passed", "OrdersTest#placesOnce");
    ObjectNode reliability = review("reliability-reviewer", "ESCALATE");
    ObjectNode code = review("code-reviewer", "APPROVED");
    for (ObjectNode review : List.of(spring, reliability, code)) {
      String reviewer = review.get("reviewer").asString();
      assertThat(
              ReviewCli.run(
                  repo,
                  new String[] {"record", "--reviewer", reviewer, "--base", "main"},
                  json(review),
                  env(repo, (p, t, r, l, d) -> {}, "")))
          .isZero();
    }
    TestEvidence.Runner passes =
        (p, tests, reports, log, timeout) -> {
          Files.createDirectories(reports);
          Files.writeString(
              reports.resolve("TEST-a.service.OrdersTest.xml"),
              "<testsuite><testcase name=\"placesOnce\"/></testsuite>");
        };
    String approval =
        comment(
            "maintainer",
            Approvals.comment(fingerprint, Approvals.escalation("reliability-reviewer")),
            "2026-11-28T00:00:00Z",
            "2026-11-28T00:00:00Z");
    String staleApproval = approval.replace(fingerprint, "sha256:" + "0".repeat(64));
    String[] gate = {"gate", "--base", "main"};

    assertThat(ReviewCli.run(repo, gate, empty(), env(repo, (p, t, r, l, d) -> {}, approval)))
        .as("the cited test did not run")
        .isEqualTo(1);
    assertThat(ReviewCli.run(repo, gate, empty(), env(repo, passes, staleApproval)))
        .as("the approval names another diff")
        .isEqualTo(1);
    assertThat(ReviewCli.run(repo, gate, empty(), env(repo, passes, approval)))
        .as("evidence held and the escalation is approved for this diff")
        .isZero();
    // As in CI: one job runs the tests, the gate's job only reads their reports.
    Path out = Files.createTempDirectory("review-evidence-test");
    assertThat(
            ReviewCli.run(
                repo,
                new String[] {"evidence", "--base", "main", "--out", out.toString()},
                empty(),
                env(repo, passes, "")))
        .isZero();
    TestEvidence.Runner forbidden =
        (p, tests, reports, log, timeout) -> {
          throw new AssertionError("the gate's job must not run the code under test");
        };
    String[] gateFromReports = {"gate", "--base", "main", "--evidence-dir", out.toString()};
    assertThat(ReviewCli.run(repo, gateFromReports, empty(), env(repo, forbidden, approval)))
        .as("decided from the evidence job's reports")
        .isZero();
    Path none = Files.createTempDirectory("review-evidence-none");
    assertThat(
            ReviewCli.run(
                repo,
                new String[] {"gate", "--base", "main", "--evidence-dir", none.toString()},
                empty(),
                env(repo, forbidden, approval)))
        .as("no reports: the evidence does not hold")
        .isEqualTo(1);
  }

  private static ReviewCli.Env env(Path repo, TestEvidence.Runner runner, String comments) {
    return new ReviewCli.Env(
        runner, comments, "author", Duration.ofMinutes(20), repo.resolve("target/logs"));
  }

  @Test
  void theGateRunsWithoutThePullRequestsProductionClasses() throws IOException {
    String script = Files.readString(Path.of("tools/review/review.sh"));
    List<String> launches = script.lines().filter(l -> l.startsWith("exec java")).toList();
    assertThat(launches).containsExactly("exec java -cp \"$classpath\" \"${main//\\//.}\" \"$@\"");
    List<String> classpath = script.lines().filter(l -> l.startsWith("classpath=")).toList();
    assertThat(classpath)
        .singleElement()
        .asString()
        .doesNotContain("target/classes")
        .contains("$harness/target/test-classes");
    assertThat(script)
        .as("refuses committed build output and rebuilds the gate from source")
        .contains("git ls-files -- target")
        .contains("rm -rf target/test-classes \"$cp_file\"");
  }

  @Test
  void theGatesJobRunsNoPullRequestCodeAndRestoresNoCache() throws IOException {
    int checked = 0;
    for (Path workflow :
        List.of(
            Path.of(".github/workflows/review.yml"), Path.of("../.github/workflows/review.yml"))) {
      if (!Files.isRegularFile(workflow)) {
        continue; // the monorepo copy exists only in the framework repository
      }
      checked++;
      String text = Files.readString(workflow);
      List<String> jobs =
          List.of(text.substring(text.indexOf("\njobs:\n")).split("(?m)^  (?=[\\w-]+:\\s*$)"));
      String gateJob =
          jobs.stream().filter(j -> j.contains("review.sh gate")).findFirst().orElseThrow();
      assertThat(gateJob)
          .as(workflow + ": the gate's job")
          .contains("--evidence-dir")
          .doesNotContain("review.sh evidence")
          .doesNotContain("actions/cache")
          .doesNotContainPattern("(?m)^\\s*cache:");
      assertThat(jobs)
          .as(workflow + ": another job runs the cited tests")
          .anyMatch(j -> j.contains("review.sh evidence") && !j.contains("review.sh gate"));
    }
    assertThat(checked > 0 || example.guardrails.PlatformCaller.thin())
        .as("review.yml was checked here, or CI calls the platform's")
        .isTrue();
  }

  /**
   * A project inside a larger repository (this one in the framework, or a team's monorepo): the
   * repository's own gates sit outside the project's diff and must still count.
   */
  @Nested
  class OutsideTheProject {
    @Test
    void theRepositorysGatesAreCritical() {
      List<String> gates =
          new java.util.ArrayList<>(
              List.of(
                  "../.github/workflows/review.yml",
                  "../.github/rulesets/main-required-checks.json",
                  "../.github/CODEOWNERS",
                  "../.github/dependabot.yml",
                  "../../.github/workflows/ci.yml"));
      // scripts/ is a gate only in the framework repository: a generated project has no
      // framework_protected_paths, and there a change to ../scripts/ is an ordinary outside file.
      boolean framework = REGISTRY.has("framework_protected_paths");
      if (framework) {
        gates.add("../scripts/new-java-project.sh");
      } else {
        assertThat(plan(file("../scripts/new-java-project.sh", "x")).risk()).isEqualTo(Risk.LOW);
      }
      for (String gate : gates) {
        Plan plan = plan(file(gate, "x"));
        assertThat(plan.risk()).as(gate).isEqualTo(Risk.CRITICAL);
        assertThat(plan.reasons())
            .as(gate)
            .contains(gate + " is protected (changes the definition of success)");
        assertThat(plan.reviewers()).as(gate).containsKey("test-reviewer");
      }
    }

    /**
     * The repository's CI is this project's CI too: a change to it needs operations and security,
     * matched by its path from the repository root however deep the project sits.
     */
    @Test
    void theRepositorysWorkflowsNeedOperationsAndSecurity() {
      for (String workflow :
          List.of(
              "../.github/workflows/review.yml",
              "../../.github/workflows/ci.yml",
              ".github/workflows/ci.yml")) {
        Plan plan = plan(file(workflow, "x"));
        assertThat(plan.areas()).as(workflow).containsExactly("delivery_pipeline");
        assertThat(plan.reviewers())
            .as(workflow)
            .containsOnlyKeys("operations-reviewer", "security-reviewer", "test-reviewer");
        assertThat(plan.reviewers().get("security-reviewer"))
            .as(workflow)
            .containsExactly(
                "delivery_pipeline: "
                    + workflow
                    + " matches .github/workflows/**"
                    + (workflow.startsWith("../") ? " from the repository root" : ""));
      }
      assertThat(plan(file("../.github/workflows/review.yml", "x")).reasons())
          .as("the area's own level is recorded, though the gate rule decides the tier")
          .contains(
              "delivery_pipeline (medium): ../.github/workflows/review.yml matches"
                  + " .github/workflows/** from the repository root");
      // A file moved out of the root's workflows still names them: to another outside directory,
      // or into the project (which removes the root's CI as surely as deleting it).
      for (String movedTo : List.of("../ci/old.yml", "ci/old.yml")) {
        Plan moved =
            plan(new ChangedFile(movedTo, "../.github/workflows/old.yml", List.of(), List.of(), 1));
        assertThat(moved.areas()).as(movedTo).containsExactly("delivery_pipeline");
        assertThat(moved.reviewers())
            .as(movedTo)
            .containsKeys("operations-reviewer", "security-reviewer");
      }
    }

    /**
     * repository_paths apply only outside the project, and paths only inside it: a trigger whose
     * two lists differ shows each is matched on its own side.
     */
    @Test
    void repositoryPathsApplyOnlyOutsideTheProject() {
      ObjectNode registry = (ObjectNode) REGISTRY.deepCopy();
      ObjectNode review = (ObjectNode) registry.get("review");
      ObjectNode trigger = review.withArray("triggers").addObject();
      trigger.put("area", "root_only");
      trigger.put("level", "low");
      trigger.putArray("paths").add("inside-only/**");
      trigger.putArray("repository_paths").add("root-only/**");
      review.withObject("required_for").putArray("root_only").add("architecture-reviewer");
      ReviewPlan plan = new ReviewPlan(registry);
      assertThat(plan.classify(List.of(file("root-only/a.txt", "x"))).areas())
          .as("an inside file matching only repository_paths")
          .doesNotContain("root_only");
      assertThat(plan.classify(List.of(file("../inside-only/a.txt", "x"))).areas())
          .as("an outside file matching only paths")
          .doesNotContain("root_only");
      assertThat(plan.classify(List.of(file("../root-only/a.txt", "x"))).areas())
          .containsExactly("root_only");
      assertThat(plan.classify(List.of(file("inside-only/a.txt", "x"))).areas())
          .containsExactly("root_only");
    }

    /** The root's composite actions run inside its workflows: gates, routed the same way. */
    @Test
    void theRepositorysCompositeActionsAreGatesWithOperationsAndSecurity() {
      for (String action :
          List.of(
              "../.github/actions/setup/action.yml",
              "../../.github/actions/setup/action.yml",
              ".github/actions/setup/action.yml")) {
        Plan plan = plan(file(action, "x"));
        assertThat(plan.risk()).as(action).isEqualTo(Risk.CRITICAL);
        assertThat(plan.reasons())
            .as(action)
            .contains(action + " is protected (changes the definition of success)");
        assertThat(plan.areas()).as(action).containsExactly("delivery_pipeline");
        assertThat(plan.reviewers())
            .as(action)
            .containsOnlyKeys("operations-reviewer", "security-reviewer", "test-reviewer");
      }
      assertThat(new ReviewPlan(REGISTRY).isGate(".github/actions/setup/action.yml"))
          .as("shown in full in the reviewed diff, not by name only")
          .isTrue();
    }

    /** Anywhere in the registry, a key this harness's schema does not have is refused. */
    @Test
    void aRegistryNewerThanTheHarnessIsRefused(@TempDir Path project) throws Exception {
      String shipped = Files.readString(Path.of("guardrails.yaml"));
      Files.writeString(project.resolve("guardrails.yaml"), shipped);
      assertThat(ReviewCli.registry(project)).isEqualTo(REGISTRY);
      assertThat(ReviewCli.harnessDirectory().resolve("docs/guardrails.schema.json")).exists();
      for (String newer :
          List.of(
              shipped.replace("\nreview:\n", "\nreview:\n  future_setting: true\n"),
              shipped.replace(
                  "  - {path: .github/actions/, hook: true, codeowners: true}",
                  "  - {path: .github/actions/, hook: true, codeowners: true, future: true}"))) {
        assertThat(newer).isNotEqualTo(shipped);
        Files.writeString(project.resolve("guardrails.yaml"), newer);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ReviewCli.registry(project))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("does not match this review harness's schema")
            .hasMessageContaining("future");
      }
    }

    /** Every command that reads the registry stops on one newer than the harness. */
    @Test
    void everyCommandRefusesANewerRegistry(@TempDir Path project) throws Exception {
      Files.writeString(
          project.resolve("guardrails.yaml"),
          Files.readString(Path.of("guardrails.yaml"))
              .replace("\nreview:\n", "\nreview:\n  future_setting: true\n"));
      Files.createDirectories(project.resolve("examples/defects"));
      ReviewCli.Env env = env(project, (p, tests, reports, log, timeout) -> {}, "");
      for (String[] command :
          List.of(
              new String[] {"plan", "--base", "main"},
              new String[] {"gate", "--base", "main"},
              new String[] {"capacity", "--print-window"},
              new String[] {"route-eval"},
              new String[] {"recall"})) {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> ReviewCli.run(project, command, empty(), env))
            .as(command[0])
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("does not match this review harness's schema");
      }
    }

    /** A registry newer than the harness is refused, not half read. */
    @Test
    void aTriggerKeyTheHarnessDoesNotKnowIsRefused() {
      ObjectNode registry = (ObjectNode) REGISTRY.deepCopy();
      ObjectNode trigger = ((ObjectNode) registry.get("review")).withArray("triggers").addObject();
      trigger.put("area", "future");
      trigger.put("level", "low");
      trigger.putArray("branch_paths").add("x/**");
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ReviewPlan(registry))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("(future) has the key branch_paths")
          .hasMessageContaining("does not know");
      for (JsonNode shipped : REGISTRY.at("/review/triggers")) {
        shipped.properties().forEach(e -> assertThat(ReviewPlan.TRIGGER_KEYS).contains(e.getKey()));
      }
    }

    /**
     * Only the root's workflows run: another directory's, and the root's other gates, select none.
     */
    @Test
    void otherFilesThereSelectNoArea() {
      for (String outside :
          List.of(
              "../go/.github/workflows/ci.yml",
              "../.github/CODEOWNERS",
              "../.github/workflows.md",
              "../scripts/new-java-project.sh")) {
        assertThat(plan(file(outside, "x")).areas()).as(outside).isEmpty();
      }
    }

    @Test
    void anyOtherFileThereKeepsTheChangeFromBeingVeryLow() {
      assertThat(plan(file("README.md"), file("LICENSE")).risk()).isEqualTo(Risk.VERY_LOW);
      for (String outside :
          List.of("../README.md", "../LICENSE", "../go/AGENTS.md", "../a/CLAUDE.md")) {
        assertThat(plan(file("README.md"), file(outside)).risk())
            .as(outside + ": another project's Markdown can be its agent instructions")
            .isEqualTo(Risk.LOW);
      }
      Plan plan = plan(file("README.md"), file("../go/main.go", "x"));
      assertThat(plan.risk()).isEqualTo(Risk.LOW);
      assertThat(plan.reasons())
          .contains("../go/main.go is not on the very-low allowlist (default: low)");
    }

    @Test
    void itSelectsNoAreaAndNoEscalation() {
      String[] lines = new String[500];
      java.util.Arrays.fill(lines, "  @Transactional");
      Plan plan =
          plan(
              file("../python-fastapi/src/main/java/a/api/Orders.java", lines),
              file("../python-fastapi/src/main/resources/db/migration/V1__x.sql", "DROP TABLE x;"));
      assertThat(plan.risk()).isEqualTo(Risk.LOW);
      assertThat(plan.areas()).isEmpty();
      assertThat(plan.reviewers()).isEmpty();
    }

    @Test
    void theProjectsOwnFilesAreUnchanged() {
      assertThat(plan(file(".github/workflows/ci.yml", "x")).risk()).isEqualTo(Risk.CRITICAL);
      assertThat(plan(file("go/main.go", "x")).risk()).isEqualTo(Risk.LOW);
    }

    @Test
    void gitReviewsTheGatesAndListsTheRest(@TempDir Path repo) throws Exception {
      Git top = new Git(repo);
      assumeTrue(gitAvailable(top), "git is required");
      Path project = repo.resolve("svc");
      Path workflow = repo.resolve(".github/workflows/ci.yml");
      Files.createDirectories(workflow.getParent());
      Files.createDirectories(project);
      Files.createDirectories(repo.resolve("go"));
      Files.writeString(workflow, "on: push\n");
      Files.writeString(repo.resolve("go/main.go"), "package main\n");
      Files.writeString(project.resolve("README.md"), "svc\n");
      top.run("init", "-q", "-b", "main");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "base");
      top.run("checkout", "-q", "-b", "feature");
      Files.writeString(workflow, "on: push\njobs: {}\n");
      Files.writeString(repo.resolve("go/main.go"), "package main\n// x\n");
      commit(top, project.resolve("README.md"), "svc, changed\n");

      Git git = new Git(project);
      ReviewPlan classifier = new ReviewPlan(REGISTRY);
      String mergeBase = git.mergeBase("main");
      String diff = git.diff(mergeBase, classifier::isGate);
      assertThat(diff)
          .startsWith("Changed outside this project (by name; the gates are shown in full):\n")
          .containsPattern(
              "(?m)^outside M 100644\\.\\.100644 [0-9a-f]{40,64}\\.\\.[0-9a-f]{40,64} \"\\.\\./go/main\\.go\"$")
          .containsPattern(
              "(?m)^outside M 100644\\.\\.100644 [0-9a-f]{40,64}\\.\\.[0-9a-f]{40,64}"
                  + " \"\\.\\./\\.github/workflows/ci\\.yml\"$")
          .contains("diff --git a/README.md b/README.md")
          .contains("diff --git a/../.github/workflows/ci.yml b/../.github/workflows/ci.yml")
          .contains("+jobs: {}")
          .doesNotContain("diff --git a/../go/main.go");
      assertThat(git.outside(mergeBase))
          .containsExactlyInAnyOrder("../.github/workflows/ci.yml", "../go/main.go");
      List<ChangedFile> files = Git.withOutside(Git.parse(diff), git.outside(mergeBase));
      assertThat(files)
          .extracting(ChangedFile::path)
          .containsExactlyInAnyOrder("README.md", "../.github/workflows/ci.yml", "../go/main.go");
      assertThat(files)
          .filteredOn(f -> f.path().equals("../.github/workflows/ci.yml"))
          .singleElement()
          .satisfies(f -> assertThat(f.addedLines()).containsExactly("jobs: {}"));
      assertThat(classifier.classify(files).risk()).isEqualTo(Risk.CRITICAL);

      assertThat(top.diff(top.mergeBase("main"), classifier::isGate))
          .as("at the repository root nothing is outside")
          .contains("diff --git a/.github/workflows/ci.yml b/.github/workflows/ci.yml")
          .contains("go/main.go");
      assertThat(top.outside(top.mergeBase("main"))).isEmpty();

      Path deeper = repo.resolve("a/svc");
      Files.createDirectories(deeper);
      Files.writeString(deeper.resolve("README.md"), "deeper\n");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "deeper");
      Git nested = new Git(deeper);
      assertThat(nested.diff(nested.mergeBase("main"), classifier::isGate))
          .contains("diff --git a/../../.github/workflows/ci.yml b/../../.github/workflows/ci.yml");
      assertThat(nested.outside(nested.mergeBase("main")))
          .contains("../../go/main.go", "../../svc/README.md");
    }

    @Test
    void aWarningFromGitIsNeverPartOfAName(@TempDir Path repo) throws Exception {
      Git top = new Git(repo);
      assumeTrue(gitAvailable(top), "git is required");
      Path workflow = repo.resolve(".github/workflows/ci.yml");
      Files.createDirectories(workflow.getParent());
      Files.createDirectories(repo.resolve("svc"));
      Files.writeString(workflow, "on: push\n");
      Files.writeString(repo.resolve("svc/README.md"), "svc\n");
      top.run("init", "-q", "-b", "main");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "base");
      // A tag named after the merge base makes every "git diff <sha>" warn that it is ambiguous.
      String base = top.head();
      top.run("tag", base);
      top.run("checkout", "-q", "-b", "feature");
      commit(top, workflow, "on: push\njobs: {}\n");

      Git git = new Git(repo.resolve("svc"));
      ReviewPlan classifier = new ReviewPlan(REGISTRY);
      String mergeBase = git.mergeBase("main");
      assertThat(mergeBase).isEqualTo(base);
      String diff = git.diff(mergeBase, classifier::isGate);
      assertThat(diff).doesNotContain("warning").contains("+jobs: {}");
      assertThat(git.outside(mergeBase)).containsExactly("../.github/workflows/ci.yml");
      assertThat(
              classifier.classify(Git.withOutside(Git.parse(diff), git.outside(mergeBase))).risk())
          .isEqualTo(Risk.CRITICAL);
    }

    @Test
    void unusualNamesAreEachOneFileAndStillGates(@TempDir Path repo) throws Exception {
      Git top = new Git(repo);
      assumeTrue(gitAvailable(top), "git is required");
      Path workflows = Files.createDirectories(repo.resolve(".github/workflows"));
      Files.createDirectories(repo.resolve("svc"));
      Files.writeString(workflows.resolve("old.yml"), "on: push\n");
      Files.writeString(repo.resolve("svc/README.md"), "svc\n");
      top.run("init", "-q", "-b", "main");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "base");
      top.run("checkout", "-q", "-b", "feature");
      List<String> names = List.of("a b.yml", "q\"x.yml", "[ab].yml", "é.yml", "tab\there.yml");
      for (String name : names) {
        Files.writeString(workflows.resolve(name), "on: push\n");
      }
      Files.delete(workflows.resolve("old.yml"));
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "names");

      Git git = new Git(repo.resolve("svc"));
      ReviewPlan classifier = new ReviewPlan(REGISTRY);
      String mergeBase = git.mergeBase("main");
      List<ChangedFile> files =
          Git.withOutside(
              Git.parse(git.diff(mergeBase, classifier::isGate)), git.outside(mergeBase));
      List<String> expected = new java.util.ArrayList<>();
      names.forEach(n -> expected.add("../.github/workflows/" + n));
      expected.add("../.github/workflows/old.yml");
      assertThat(files).extracting(ChangedFile::path).containsExactlyInAnyOrderElementsOf(expected);
      assertThat(files)
          .as("each added gate's content is in the reviewed diff")
          .filteredOn(f -> !f.path().endsWith("old.yml"))
          .allSatisfy(f -> assertThat(f.addedLines()).containsExactly("on: push"));
      assertThat(files)
          .filteredOn(f -> f.path().endsWith("old.yml"))
          .singleElement()
          .satisfies(f -> assertThat(f.removedLines()).containsExactly("on: push"));
      Plan plan = classifier.classify(files);
      assertThat(plan.risk()).isEqualTo(Risk.CRITICAL);
      for (String path : expected) {
        assertThat(plan.reasons())
            .contains(path + " is protected (changes the definition of success)");
      }
    }

    @Test
    void anOutsideNameCannotForgeALineOfTheDiff(@TempDir Path repo) throws Exception {
      Git top = new Git(repo);
      assumeTrue(gitAvailable(top), "git is required");
      Files.createDirectories(repo.resolve("svc"));
      Files.createDirectories(repo.resolve("go"));
      Files.writeString(repo.resolve("svc/README.md"), "svc\n");
      Path script = repo.resolve("go/build.sh");
      Files.writeString(script, "echo\n");
      top.run("init", "-q", "-b", "main");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "base");
      top.run("checkout", "-q", "-b", "feature");
      String forged = "x\ndiff --git a-y b-y\n+z" + Character.toString(0x2028) + "w";
      Files.writeString(repo.resolve("go").resolve(forged), "a\n");
      Files.writeString(script, "echo changed\n"); // already listed before its mode changes
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "forge");

      Git git = new Git(repo.resolve("svc"));
      String mergeBase = git.mergeBase("main");
      String diff = git.diff(mergeBase, name -> false);
      assertThat(diff.lines().filter(l -> l.startsWith("diff --git"))).isEmpty();
      assertThat(diff).contains("\"../go/x\\u000adiff --git a-y b-y\\u000a+z\\u2028w\"");
      assertThat(Git.parse(diff)).isEmpty();

      // A mode-only change keeps the blob but changes the listing, and so the fingerprint.
      String before = git.diff(mergeBase, name -> false);
      assertThat(before).contains("outside M 100644..100644 ");
      top.run("update-index", "--chmod=+x", "go/build.sh");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "chmod");
      String after = git.diff(mergeBase, name -> false);
      assertThat(after).contains("outside M 100644..100755 ").isNotEqualTo(before);
      assertThat(Git.fingerprint(after)).isNotEqualTo(Git.fingerprint(before));
    }

    @Test
    void gitNamesAreUnquoted() {
      assertThat(Git.unquote("\"\\303\\251.yml\"")).isEqualTo("é.yml");
      assertThat(Git.unquote("\"a\\tb\\n\\\"c\\\\\"")).isEqualTo("a\tb\n\"c\\");
      assertThat(Git.unquote("plain name")).isEqualTo("plain name");
      List<ChangedFile> files =
          Git.parse(
              "diff --git a/a b.txt b/a b.txt\n--- a/a b.txt\t\n+++ b/a b.txt\t\n@@ -1 +1 @@\n+x\n");
      assertThat(files).extracting(ChangedFile::path).containsExactly("a b.txt");
    }

    @Test
    void thePlanCommandCountsEveryFileOutsideTheProject(@TempDir Path repo) throws Exception {
      Git top = new Git(repo);
      assumeTrue(gitAvailable(top), "git is required");
      Path project = repo.resolve("svc");
      Files.createDirectories(project);
      Files.copy(Path.of("guardrails.yaml"), project.resolve("guardrails.yaml"));
      Files.writeString(project.resolve("README.md"), "svc\n");
      Path other = repo.resolve("go/main.go");
      Files.createDirectories(other.getParent());
      Files.writeString(other, "package main\n");
      top.run("init", "-q", "-b", "main");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "base");
      top.run("checkout", "-q", "-b", "feature");
      Files.writeString(other, "package main\n// x\n");
      commit(top, project.resolve("README.md"), "svc, changed\n");

      var out = new java.io.ByteArrayOutputStream();
      var saved = System.out;
      System.setOut(new java.io.PrintStream(out, true, StandardCharsets.UTF_8));
      try {
        assertThat(
                ReviewCli.run(
                    project,
                    new String[] {"plan", "--base", "main"},
                    empty(),
                    env(project, (p, tests, reports, log, timeout) -> {}, "")))
            .isZero();
      } finally {
        System.setOut(saved);
      }
      assertThat(out.toString(StandardCharsets.UTF_8))
          .as("Markdown in the project, Go outside it: not very low")
          .contains("Risk: LOW")
          .contains("../go/main.go is not on the very-low allowlist")
          .doesNotContain("eligible for auto-merge");
    }

    @Test
    void aReviewStopsCountingWhenTheRepositorysWorkflowChanges(@TempDir Path repo)
        throws Exception {
      Git top = new Git(repo);
      assumeTrue(gitAvailable(top), "git is required");
      Path project = repo.resolve("svc");
      Files.createDirectories(project.resolve("docs"));
      Files.copy(Path.of("guardrails.yaml"), project.resolve("guardrails.yaml"));
      Files.copy(
          Path.of("docs/review-result.schema.json"),
          project.resolve("docs/review-result.schema.json"));
      Path workflow = repo.resolve(".github/workflows/ci.yml");
      Files.createDirectories(workflow.getParent());
      Files.writeString(workflow, "on: push\n");
      Path other = repo.resolve("go/main.go");
      Files.createDirectories(other.getParent());
      Files.writeString(other, "package main\n");
      top.run("init", "-q", "-b", "main");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "base");
      top.run("checkout", "-q", "-b", "feature");
      commit(top, workflow, "on: push\njobs: {}\n");

      String[] gate = {"gate", "--base", "main"};
      ReviewCli.Env env = env(project, (p, tests, reports, log, timeout) -> {}, "");
      assertThat(ReviewCli.run(project, gate, empty(), env))
          .as("a workflow change needs reviews")
          .isEqualTo(1);
      assertThat(
              ReviewCli.run(
                  project,
                  new String[] {"record", "--reviewer", "test-reviewer", "--base", "main"},
                  json(review("test-reviewer", "APPROVED")),
                  env))
          .isZero();
      assertThat(ReviewCli.run(project, gate, empty(), env))
          .as("the root's workflows also need operations and security")
          .isEqualTo(1);
      for (String reviewer : List.of("operations-reviewer", "security-reviewer")) {
        assertThat(
                ReviewCli.run(
                    project,
                    new String[] {"record", "--reviewer", reviewer, "--base", "main"},
                    json(review(reviewer, "APPROVED")),
                    env))
            .isZero();
      }
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "review");
      assertThat(ReviewCli.run(project, gate, empty(), env)).as("reviewed").isZero();

      commit(top, other, "package main\n// x\n");
      assertThat(ReviewCli.run(project, gate, empty(), env))
          .as("a file outside the project that is not a gate is still in the fingerprint")
          .isEqualTo(1);
      for (String reviewer : List.of("test-reviewer", "operations-reviewer", "security-reviewer")) {
        assertThat(
                ReviewCli.run(
                    project,
                    new String[] {"record", "--reviewer", reviewer, "--base", "main"},
                    json(review(reviewer, "APPROVED")),
                    env))
            .isZero();
      }
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
      top.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "again");
      assertThat(ReviewCli.run(project, gate, empty(), env)).as("reviewed again").isZero();

      commit(top, workflow, "on: push\njobs: {build: {}}\n");
      assertThat(ReviewCli.run(project, gate, empty(), env))
          .as("the workflow changed after review")
          .isEqualTo(1);
    }
  }

  private static void commit(Git git, Path file, String content) throws Exception {
    Files.writeString(file, content);
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qam", "change");
  }

  private static boolean gitAvailable(Git git) {
    try {
      git.run("--version");
      return true;
    } catch (Exception e) {
      return false;
    }
  }

  private static ByteArrayInputStream empty() {
    return new ByteArrayInputStream(new byte[0]);
  }

  private static ByteArrayInputStream json(JsonNode node) {
    return new ByteArrayInputStream(node.toString().getBytes(StandardCharsets.UTF_8));
  }
}
