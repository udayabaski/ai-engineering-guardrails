package example.orders.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * Remembers which order a customer's Idempotency-Key produced, and for which request. Keys are
 * scoped to the customer: the same key from another customer is a different request.
 */
@Entity
@Table(name = "idempotency_keys")
public class IdempotencyKeyEntity {
  /** The unique constraint on (tenant_id, customer_id, idem_key), from migration V3. */
  public static final String UNIQUE_KEY = "idempotency_keys_tenant_customer_key";

  @Id private UUID id;

  @Column(name = "tenant_id", nullable = false, updatable = false)
  private String tenantId;

  @Column(name = "customer_id", nullable = false, updatable = false)
  private String customerId;

  @Column(name = "idem_key", nullable = false, updatable = false)
  private String key;

  @Column(name = "request_hash", nullable = false, updatable = false)
  private String requestHash;

  @Column(name = "order_id", nullable = false, updatable = false)
  private UUID orderId;

  @Column(name = "created_at", nullable = false, updatable = false)
  private Instant createdAt;

  protected IdempotencyKeyEntity() {}

  public IdempotencyKeyEntity(
      UUID id,
      String tenantId,
      String customerId,
      String key,
      String requestHash,
      UUID orderId,
      Instant createdAt) {
    this.id = id;
    this.tenantId = tenantId;
    this.customerId = customerId;
    this.key = key;
    this.requestHash = requestHash;
    this.orderId = orderId;
    this.createdAt = createdAt;
  }

  public String getKey() {
    return key;
  }

  public String getRequestHash() {
    return requestHash;
  }

  public UUID getOrderId() {
    return orderId;
  }
}
