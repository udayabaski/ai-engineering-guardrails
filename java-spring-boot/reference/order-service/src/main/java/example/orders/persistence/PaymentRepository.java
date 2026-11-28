package example.orders.persistence;

import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/** Payments. */
public interface PaymentRepository extends JpaRepository<PaymentEntity, UUID> {
  long countByOrderId(UUID orderId);
}
