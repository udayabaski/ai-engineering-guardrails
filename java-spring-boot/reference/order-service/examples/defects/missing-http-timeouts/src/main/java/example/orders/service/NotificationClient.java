package example.orders.service;

import example.orders.config.OrdersProperties;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Calls the notification service. */
@Component
public class NotificationClient {
  private final RestClient rest;

  public NotificationClient(RestClient.Builder builder, OrdersProperties properties) {
    this.rest = builder.baseUrl(properties.notification().baseUrl()).build();
  }

  public void orderPlaced(UUID orderId, String tenantId) {
    rest.post()
        .uri("/notifications/order-placed")
        .body(Map.of("orderId", orderId, "tenantId", tenantId))
        .retrieve()
        .toBodilessEntity();
  }
}
