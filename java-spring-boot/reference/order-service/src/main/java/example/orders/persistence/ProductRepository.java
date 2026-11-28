package example.orders.persistence;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/** Products and stock. Reservation is one conditional update, so stock never goes negative. */
public interface ProductRepository extends JpaRepository<ProductEntity, UUID> {
  Optional<ProductEntity> findByTenantIdAndSku(String tenantId, String sku);

  /** Returns 1 if the stock was reserved, 0 if not enough was available. */
  @Transactional
  @Modifying
  @Query(
      "update ProductEntity p set p.available = p.available - :quantity"
          + " where p.id = :id and p.available >= :quantity")
  int reserve(@Param("id") UUID id, @Param("quantity") int quantity);

  @Transactional
  @Modifying
  @Query(
      "update ProductEntity p set p.available = p.available + :quantity"
          + " where p.tenantId = :tenantId and p.sku = :sku")
  int release(
      @Param("tenantId") String tenantId,
      @Param("sku") String sku,
      @Param("quantity") int quantity);
}
