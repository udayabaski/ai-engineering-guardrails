package example.orders.messaging;

import example.orders.service.PaymentMessage;
import example.orders.service.PaymentService;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Consumes payment events. Deduplication lives in {@link PaymentService}. */
@Component
public class PaymentEventsListener {
  private final PaymentService payments;
  private final JsonMapper json;

  public PaymentEventsListener(PaymentService payments, JsonMapper json) {
    this.payments = payments;
    this.json = json;
  }

  @KafkaListener(topics = "${orders.topics.payments}", groupId = "order-service")
  public void onMessage(String payload) {
    payments.record(json.readValue(payload, PaymentMessage.class));
  }
}
