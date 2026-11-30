package example.orders.service;

import example.orders.persistence.OrderRepository;
import example.orders.persistence.PaymentEntity;
import example.orders.persistence.PaymentRepository;
import example.orders.persistence.ProcessedMessageEntity;
import example.orders.persistence.ProcessedMessageRepository;
import java.time.Clock;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records payments. Kafka delivers at least once, so the same message can arrive twice: the message
 * id is stored in the same transaction as the payment, and a repeat is ignored.
 */
@Service
public class PaymentService {
  private final ProcessedMessageRepository processed;
  private final PaymentRepository payments;
  private final OrderRepository orders;
  private final OrderCacheEvictions evictions;
  private final Clock clock;

  public PaymentService(
      ProcessedMessageRepository processed,
      PaymentRepository payments,
      OrderRepository orders,
      OrderCacheEvictions evictions,
      Clock clock) {
    this.processed = processed;
    this.payments = payments;
    this.orders = orders;
    this.evictions = evictions;
    this.clock = clock;
  }

  /** Returns false if this message was already processed. */
  @Transactional
  public boolean record(PaymentMessage message) {
    if (processed.existsById(message.messageId())) {
      // A redelivery must still clear a cached order whose eviction has not succeeded yet.
      evictions.evictAfterCommit(message.tenantId(), message.orderId());
      return false;
    }
    processed.save(new ProcessedMessageEntity(message.messageId(), clock.instant()));
    payments.save(
        new PaymentEntity(
            UUID.randomUUID(),
            message.tenantId(),
            message.orderId(),
            message.amount(),
            clock.instant()));
    orders
        .findByIdAndTenantId(message.orderId(), message.tenantId())
        .ifPresent(order -> {
          order.markPaid();
          evictions.evictAfterCommit(message.tenantId(), message.orderId());
        });
    return true;
  }
}
