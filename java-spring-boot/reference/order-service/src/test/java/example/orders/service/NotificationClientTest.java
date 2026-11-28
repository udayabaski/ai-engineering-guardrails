package example.orders.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.sun.net.httpserver.HttpServer;
import example.orders.config.OrdersProperties;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/** A slow or unreachable notification service must fail fast, never hang the caller. */
class NotificationClientTest {
  private HttpServer server;
  private volatile Duration delay = Duration.ZERO;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/notifications/order-placed",
        exchange -> {
          try {
            Thread.sleep(delay);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          exchange.sendResponseHeaders(204, -1);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private NotificationClient client() {
    URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    OrdersProperties properties =
        new OrdersProperties(
            "EUR",
            100,
            new OrdersProperties.Notification(base, Duration.ofMillis(500), Duration.ofMillis(300)),
            new OrdersProperties.Topics("orders", "payments"));
    return new NotificationClient(RestClient.builder(), properties);
  }

  @Test
  void succeedsWhenTheServiceAnswers() {
    assertThatCode(() -> client().orderPlaced(UUID.randomUUID(), "acme"))
        .doesNotThrowAnyException();
  }

  @Test
  void slowServiceTimesOutQuickly() {
    delay = Duration.ofSeconds(3);
    NotificationClient client = client();
    assertTimeoutPreemptively(
        Duration.ofSeconds(2),
        () ->
            assertThatThrownBy(() -> client.orderPlaced(UUID.randomUUID(), "acme"))
                .isInstanceOf(ResourceAccessException.class));
  }
}
