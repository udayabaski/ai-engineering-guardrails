package example.orders.persistence;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/** An order. Every query filters by {@code tenantId}; the services never load across tenants. */
@Entity
@Table(name = "orders")
public class OrderEntity {
  @Id private UUID id;

  @Column(name = "tenant_id", nullable = false, updatable = false)
  private String tenantId;

  @Column(name = "customer_id", nullable = false, updatable = false)
  private String customerId;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private OrderStatus status;

  @Column(nullable = false)
  private BigDecimal total;

  @Column(nullable = false, length = 3)
  private String currency;

  @Column(name = "created_at", nullable = false, updatable = false)
  private Instant createdAt;

  @Version private long version;

  @OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true)
  @OrderBy("lineNo")
  private List<OrderLineEntity> lines = new ArrayList<>();

  protected OrderEntity() {}

  public OrderEntity(
      UUID id, String tenantId, String customerId, String currency, Instant createdAt) {
    this.id = id;
    this.tenantId = tenantId;
    this.customerId = customerId;
    this.currency = currency;
    this.createdAt = createdAt;
    this.status = OrderStatus.PLACED;
    this.total = BigDecimal.ZERO;
  }

  public void addLine(String sku, int quantity, BigDecimal unitPrice) {
    lines.add(new OrderLineEntity(this, lines.size() + 1, sku, quantity, unitPrice));
    total = total.add(unitPrice.multiply(BigDecimal.valueOf(quantity)));
  }

  /** Returns false if the order can no longer be cancelled. */
  public boolean cancel() {
    if (status != OrderStatus.PLACED) {
      return false;
    }
    status = OrderStatus.CANCELLED;
    return true;
  }

  public void markPaid() {
    if (status == OrderStatus.PLACED) {
      status = OrderStatus.PAID;
    }
  }

  public UUID getId() {
    return id;
  }

  public String getTenantId() {
    return tenantId;
  }

  public String getCustomerId() {
    return customerId;
  }

  public OrderStatus getStatus() {
    return status;
  }

  public BigDecimal getTotal() {
    return total;
  }

  public String getCurrency() {
    return currency;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public long getVersion() {
    return version;
  }

  public List<OrderLineEntity> getLines() {
    return Collections.unmodifiableList(lines);
  }
}
