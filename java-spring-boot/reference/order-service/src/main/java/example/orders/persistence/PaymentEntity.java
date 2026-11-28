package example.orders.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** A payment received for an order. */
@Entity
@Table(name = "payments")
public class PaymentEntity {
  @Id private UUID id;

  @Column(name = "tenant_id", nullable = false, updatable = false)
  private String tenantId;

  @Column(name = "order_id", nullable = false, updatable = false)
  private UUID orderId;

  @Column(nullable = false, updatable = false)
  private BigDecimal amount;

  @Column(name = "received_at", nullable = false, updatable = false)
  private Instant receivedAt;

  protected PaymentEntity() {}

  public PaymentEntity(
      UUID id, String tenantId, UUID orderId, BigDecimal amount, Instant receivedAt) {
    this.id = id;
    this.tenantId = tenantId;
    this.orderId = orderId;
    this.amount = amount;
    this.receivedAt = receivedAt;
  }

  public UUID getOrderId() {
    return orderId;
  }
}
