package example.orders.service;

import example.orders.persistence.OrderRepository;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Cached order reads, keyed by tenant and id. A separate bean from {@link OrderService} so the
 * cache proxy is not bypassed by self-invocation. Authorization happens in the caller, after the
 * cache, because the cache is shared by all users of a tenant.
 */
@Component
public class OrderReader {
  public static final String CACHE = "orders";

  private final OrderRepository orders;

  public OrderReader(OrderRepository orders) {
    this.orders = orders;
  }

  @Transactional(readOnly = true)
  @Cacheable(cacheNames = CACHE, key = "#tenantId + ':' + #id", unless = "#result == null")
  public @Nullable OrderView find(String tenantId, UUID id) {
    return orders.findByIdAndTenantId(id, tenantId).map(OrderView::from).orElse(null);
  }

  @CacheEvict(cacheNames = CACHE, key = "#tenantId + ':' + #id")
  public void evict(String tenantId, UUID id) {
    // Eviction is done by the annotation; the cache is transaction-aware (after commit).
  }
}
