package example.orders.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

/** Consumed message ids. */
public interface ProcessedMessageRepository extends JpaRepository<ProcessedMessageEntity, String> {}
