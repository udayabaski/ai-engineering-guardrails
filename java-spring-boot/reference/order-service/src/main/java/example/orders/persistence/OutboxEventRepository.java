package example.orders.persistence;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/** Outbox events. */
public interface OutboxEventRepository extends JpaRepository<OutboxEventEntity, UUID> {
  List<OutboxEventEntity> findTop100ByPublishedAtIsNullOrderByCreatedAt();

  List<OutboxEventEntity> findByAggregateId(UUID aggregateId);
}
