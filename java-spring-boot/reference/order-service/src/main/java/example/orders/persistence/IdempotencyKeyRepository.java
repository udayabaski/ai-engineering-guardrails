package example.orders.persistence;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Idempotency keys. */
public interface IdempotencyKeyRepository extends JpaRepository<IdempotencyKeyEntity, UUID> {
  Optional<IdempotencyKeyEntity> findByTenantIdAndCustomerIdAndKey(
      String tenantId, String customerId, String key);

  /**
   * Serializes requests with the same key: holds a PostgreSQL advisory lock on it until the
   * transaction ends, so a concurrent retry waits for the first request and then replays its order.
   */
  @Query(
      value = "select count(*) from (select pg_advisory_xact_lock(hashtextextended(:lock, 0))) l",
      nativeQuery = true)
  long lockKey(@Param("lock") String lock);

  @Query(value = "select current_setting('lock_timeout')", nativeQuery = true)
  String lockTimeout();

  @Query(value = "select set_config('lock_timeout', :timeout, true)", nativeQuery = true)
  String changeLockTimeout(@Param("timeout") String timeout);
}
