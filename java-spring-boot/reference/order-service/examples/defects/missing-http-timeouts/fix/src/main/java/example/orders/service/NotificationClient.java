package example.orders.service;

import example.orders.config.OrdersProperties;
import java.net.http.HttpClient;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Calls the notification service with explicit connect and read timeouts. */
@Component
public class NotificationClient {
  private final RestClient rest;

  public NotificationClient(RestClient.Builder builder, OrdersProperties properties) {
    OrdersProperties.Notification settings = properties.notification();
    HttpClient http = HttpClient.newBuilder().connectTimeout(settings.connectTimeout()).build();
    JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(http);
    requests.setReadTimeout(settings.readTimeout());
    this.rest = builder.baseUrl(settings.baseUrl()).requestFactory(requests).build();
  }

  public void orderPlaced(UUID orderId, String tenantId) {
    rest.post()
        .uri("/notifications/order-placed")
        .body(Map.of("orderId", orderId, "tenantId", tenantId))
        .retrieve()
        .toBodilessEntity();
  }
}
