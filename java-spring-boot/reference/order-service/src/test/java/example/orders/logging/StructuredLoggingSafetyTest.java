package example.orders.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import example.orders.service.NotificationClient;
import example.orders.service.OrderNotifier;
import example.orders.service.OrderPlacedEvent;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Evidence for the CRLF_INJECTION_LOGS decision (docs/static-analysis-exclusions.md, EX-4). Starts
 * Spring Boot's logging system with the production log format and checks that attacker-controlled
 * text, in a message argument or an exception message, cannot forge a log record.
 */
@ExtendWith(OutputCaptureExtension.class)
class StructuredLoggingSafetyTest {
  private static final String FORGED = "FORGED 2026-01-01 INFO admin logged in";
  private static final String FORGED_JSON = "{\"message\":\"forged\",\"log.level\":\"INFO\"}";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private ConfigurableApplicationContext context;

  /** Minimal context: only logging is initialized, with the production format. */
  @Configuration(proxyBeanMethods = false)
  static class LoggingOnly {}

  /** Loads the real application.properties, so logging uses the production configuration. */
  @BeforeEach
  void startLoggingWithProductionConfiguration() {
    context = startLogging();
  }

  @AfterEach
  void stop() {
    context.close();
  }

  /** Command-line arguments override application.properties. */
  private static ConfigurableApplicationContext startLogging(String... args) {
    return new SpringApplicationBuilder(LoggingOnly.class).web(WebApplicationType.NONE).run(args);
  }

  /**
   * Negative control: with plain-text logs the same input does forge a line. This proves the
   * assertions below detect forgery, and that the safety depends on the structured format.
   */
  @Test
  void plainTextLogsAreForgeable(CapturedOutput output) {
    context.close();
    context = startLogging("--logging.structured.format.console=");
    LoggerFactory.getLogger("probe.plain").warn("Lookup for {} failed", "sku-1\r\n" + FORGED);

    assertThat(output.getOut().lines()).anyMatch(line -> line.startsWith(FORGED));
  }

  @Test
  void productionConfigurationLogsStructuredJson() throws IOException {
    assertThat(productionFormat()).isEqualTo("ecs");
    // A custom Logback or Log4j2 file would replace the structured encoder.
    for (String file :
        List.of("logback.xml", "logback-spring.xml", "log4j2.xml", "log4j2-spring.xml")) {
      assertThat(new ClassPathResource(file).exists()).as(file).isFalse();
    }
  }

  @Test
  void crlfInMessageArgumentCannotForgeARecord(CapturedOutput output) {
    Logger log = LoggerFactory.getLogger("probe.argument");
    log.warn("Lookup for {} failed", "sku-1\r\n" + FORGED + "\n" + FORGED_JSON);

    JsonNode record = onlyRecordFrom(output, "probe.argument");
    assertThat(record.get("message").asString()).contains("\r\n" + FORGED);
    assertNoForgedLines(output);
  }

  /** The fluent API's key-value pairs become separate JSON fields, escaped like the message. */
  @Test
  void crlfInKeyValueFieldCannotForgeARecord(CapturedOutput output) {
    LoggerFactory.getLogger("probe.keyvalue")
        .atWarn()
        .addKeyValue("sku", "sku-1\r\n" + FORGED + "\n" + FORGED_JSON)
        .log("Lookup failed");

    JsonNode record = onlyRecordFrom(output, "probe.keyvalue");
    assertThat(record.get("sku").asString()).contains("\r\n" + FORGED);
    assertNoForgedLines(output);
  }

  @Test
  void maliciousExceptionMessageAndStackTraceStayInsideOneRecord(CapturedOutput output) {
    Logger log = LoggerFactory.getLogger("probe.exception");
    log.warn("Call failed", new IllegalStateException("boom\r\n" + FORGED + "\n" + FORGED_JSON));

    JsonNode record = onlyRecordFrom(output, "probe.exception");
    assertThat(record.at("/error/type").asString()).isEqualTo("java.lang.IllegalStateException");
    assertThat(record.at("/error/message").asString()).contains("\r\n" + FORGED);
    String stackTrace = record.at("/error/stack_trace").asString();
    assertThat(stackTrace).contains("\tat ").contains(getClass().getName());
    assertNoForgedLines(output);
  }

  @Test
  void orderNotifierFailureLogIsSafe(CapturedOutput output) {
    NotificationClient client = mock(NotificationClient.class);
    doThrow(new RestClientException("503 from upstream\r\n" + FORGED + "\n" + FORGED_JSON))
        .when(client)
        .orderPlaced(any(), any());
    UUID orderId = UUID.randomUUID();

    new OrderNotifier(client).onOrderPlaced(new OrderPlacedEvent(orderId, "acme\r\n" + FORGED));

    JsonNode record = onlyRecordFrom(output, OrderNotifier.class.getName());
    assertThat(record.get("message").asString()).isEqualTo("Order notification failed");
    assertThat(record.get("orderId").asString()).isEqualTo(orderId.toString());
    assertThat(record.at("/error/message").asString()).contains(FORGED);
    assertNoForgedLines(output);
  }

  /** Every output line is one JSON record; none begins with attacker-controlled text. */
  private static void assertNoForgedLines(CapturedOutput output) {
    for (String line : output.getOut().lines().filter(l -> !l.isBlank()).toList()) {
      assertThat(line).doesNotStartWith("FORGED").doesNotStartWith("{\"message\":\"forged\"");
      assertThat(JSON.readTree(line).has("@timestamp")).as(line).isTrue();
    }
  }

  private static JsonNode onlyRecordFrom(CapturedOutput output, String logger) {
    List<JsonNode> records =
        output
            .getOut()
            .lines()
            .filter(l -> !l.isBlank())
            .map(JSON::readTree)
            .filter(r -> logger.equals(r.at("/log/logger").asString()))
            .toList();
    assertThat(records).hasSize(1);
    return records.get(0);
  }

  private static String productionFormat() throws IOException {
    Properties properties = new Properties();
    try (InputStream in = new ClassPathResource("application.properties").getInputStream()) {
      properties.load(in);
    }
    return properties.getProperty("logging.structured.format.console", "");
  }
}
