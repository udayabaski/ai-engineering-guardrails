package example.orders.service;

import static org.assertj.core.api.Assertions.assertThat;

import example.orders.persistence.IdempotencyKeyEntity;
import java.sql.SQLException;
import org.hibernate.exception.ConstraintViolationException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * Guards the 409 mapping: only a violation of the idempotency key's unique constraint is a key in
 * use (retryable); any other integrity violation stays an error, never a retryable conflict.
 */
class KeyConflictTest {
  private static DataIntegrityViolationException violation(@Nullable String constraint) {
    return new DataIntegrityViolationException(
        "could not execute statement",
        new ConstraintViolationException("violation", new SQLException("23505"), constraint));
  }

  @Test
  void theKeysUniqueConstraintIsAKeyConflict() {
    assertThat(OrderService.isKeyConflict(violation(IdempotencyKeyEntity.UNIQUE_KEY))).isTrue();
  }

  @Test
  void anyOtherViolationIsNot() {
    assertThat(OrderService.isKeyConflict(violation("idempotency_keys_order_id_fkey"))).isFalse();
    assertThat(OrderService.isKeyConflict(violation(null))).isFalse();
    assertThat(OrderService.isKeyConflict(new DataIntegrityViolationException("no cause")))
        .isFalse();
  }
}
