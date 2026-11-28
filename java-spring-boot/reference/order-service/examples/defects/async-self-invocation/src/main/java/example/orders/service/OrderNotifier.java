package example.orders.service;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.client.RestClientException;

/**
 * Sends the order-placed notification after the order commits, on the bounded application task
 * executor, so a slow notification service never delays the customer's request.
 */
@Component
public class OrderNotifier {
  private static final Logger log = LoggerFactory.getLogger(OrderNotifier.class);

  private final NotificationClient client;

  public OrderNotifier(NotificationClient client) {
    this.client = client;
  }

  @TransactionalEventListener
  public void onOrderPlaced(OrderPlacedEvent event) {
    send(event);
  }

  @Async
  public void send(OrderPlacedEvent event) {
    UUID orderId = event.orderId();
    try {
      client.orderPlaced(orderId, event.tenantId());
    } catch (RestClientException e) {
      // The id goes into its own structured field, never into the message text.
      log.atWarn().addKeyValue("orderId", orderId).setCause(e).log("Order notification failed");
    }
  }
}
