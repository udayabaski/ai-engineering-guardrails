package example.orders.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.UUID;

/** A product and its available stock, per tenant. */
@Entity
@Table(name = "products")
public class ProductEntity {
  @Id private UUID id;

  @Column(name = "tenant_id", nullable = false, updatable = false)
  private String tenantId;

  @Column(nullable = false, updatable = false)
  private String sku;

  @Column(nullable = false)
  private BigDecimal price;

  @Column(nullable = false)
  private int available;

  protected ProductEntity() {}

  public ProductEntity(UUID id, String tenantId, String sku, BigDecimal price, int available) {
    this.id = id;
    this.tenantId = tenantId;
    this.sku = sku;
    this.price = price;
    this.available = available;
  }

  public void restock(BigDecimal newPrice, int newAvailable) {
    this.price = newPrice;
    this.available = newAvailable;
  }

  public UUID getId() {
    return id;
  }

  public String getSku() {
    return sku;
  }

  public BigDecimal getPrice() {
    return price;
  }

  public int getAvailable() {
    return available;
  }
}
