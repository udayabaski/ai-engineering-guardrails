package example.orders.service;

import example.orders.config.OrdersProperties;
import example.orders.persistence.IdempotencyKeyEntity;
import example.orders.persistence.IdempotencyKeyRepository;
import example.orders.persistence.OrderEntity;
import example.orders.persistence.OrderLineEntity;
import example.orders.persistence.OrderRepository;
import example.orders.persistence.OutboxEventEntity;
import example.orders.persistence.OutboxEventRepository;
import example.orders.persistence.ProductEntity;
import example.orders.persistence.ProductRepository;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Placing, reading, listing and cancelling orders. */
@Service
public class OrderService {
  /** How long a request waits for another request with the same idempotency key. */
  static final Duration KEY_LOCK_TIMEOUT = Duration.ofSeconds(2);

  private final OrderRepository orders;
  private final ProductRepository products;
  private final IdempotencyKeyRepository idempotencyKeys;
  private final OutboxEventRepository outbox;
  private final OrderReader reader;
  private final OrderMetrics metrics;
  private final ApplicationEventPublisher events;
  private final OrdersProperties properties;
  private final JsonMapper json;
  private final Clock clock;

  public OrderService(
      OrderRepository orders,
      ProductRepository products,
      IdempotencyKeyRepository idempotencyKeys,
      OutboxEventRepository outbox,
      OrderReader reader,
      OrderMetrics metrics,
      ApplicationEventPublisher events,
      OrdersProperties properties,
      JsonMapper json,
      Clock clock) {
    this.orders = orders;
    this.products = products;
    this.idempotencyKeys = idempotencyKeys;
    this.outbox = outbox;
    this.reader = reader;
    this.metrics = metrics;
    this.events = events;
    this.properties = properties;
    this.json = json;
    this.clock = clock;
  }

  /**
   * Reserves stock for every item and records the order, its idempotency key and its outbox event
   * in one transaction: either all of it happens or none of it.
   */
  @Transactional
  public OrderView place(CurrentUser user, String idempotencyKey, PlaceOrderCommand command) {
    String hash = sha256(command.canonical());
    // A concurrent request with the same key waits here until the first one ends, then replays its
    // order, instead of racing it for stock (it could fail as out of stock after the first one
    // won).
    lockKey(user.tenantId() + "|" + user.userId() + "|" + idempotencyKey, idempotencyKey);
    var previous =
        idempotencyKeys.findByTenantIdAndCustomerIdAndKey(
            user.tenantId(), user.userId(), idempotencyKey);
    if (previous.isPresent()) {
      if (!MessageDigest.isEqual(
          previous.get().getRequestHash().getBytes(StandardCharsets.UTF_8),
          hash.getBytes(StandardCharsets.UTF_8))) {
        throw new IdempotencyConflictException(idempotencyKey);
      }
      UUID orderId = previous.get().getOrderId();
      return orders
          .findByIdAndTenantId(orderId, user.tenantId())
          .filter(o -> user.userId().equals(o.getCustomerId()))
          .map(OrderView::from)
          .orElseThrow(() -> new OrderNotFoundException(orderId));
    }
    OrderEntity order =
        new OrderEntity(
            UUID.randomUUID(),
            user.tenantId(),
            user.userId(),
            properties.currency(),
            clock.instant());
    // Stock rows are locked in one order (by SKU), whatever the order of the request, so two orders
    // for the same products cannot deadlock. The lines keep the order of the request.
    List<PlaceOrderCommand.Item> items = command.items();
    BigDecimal[] prices = new BigDecimal[items.size()];
    IntStream.range(0, items.size())
        .boxed()
        .sorted(Comparator.comparing(i -> items.get(i).sku()))
        .forEach(i -> prices[i] = reserve(user, items.get(i)));
    for (int i = 0; i < items.size(); i++) {
      order.addLine(items.get(i).sku(), items.get(i).quantity(), prices[i]);
    }
    orders.save(order);
    claimKey(
        new IdempotencyKeyEntity(
            UUID.randomUUID(),
            user.tenantId(),
            user.userId(),
            idempotencyKey,
            hash,
            order.getId(),
            clock.instant()));
    OrderView view = OrderView.from(order);
    outbox.save(
        new OutboxEventEntity(
            UUID.randomUUID(),
            order.getId(),
            "OrderPlaced",
            json.writeValueAsString(view),
            clock.instant()));
    metrics.orderPlaced(view);
    events.publishEvent(new OrderPlacedEvent(order.getId(), user.tenantId()));
    return view;
  }

  /** The caller's order, or not found: another customer's order is indistinguishable from none. */
  public OrderView get(CurrentUser user, UUID id) {
    OrderView order = reader.find(user.tenantId(), id);
    if (order == null || !user.canSee(order.customerId())) {
      throw new OrderNotFoundException(id);
    }
    return order;
  }

  /** The order entity, for callers that need all of it. */
  @Transactional(readOnly = true)
  public OrderEntity entity(CurrentUser user, UUID id) {
    return orders
        .findByIdAndTenantId(id, user.tenantId())
        .filter(o -> user.canSee(o.getCustomerId()))
        .orElseThrow(() -> new OrderNotFoundException(id));
  }

  /** A page of orders; the page size is capped on the server, whatever the client asks for. */
  @Transactional(readOnly = true)
  public OrderPage list(CurrentUser user, int page, int requestedSize) {
    int size = Math.min(requestedSize, properties.maxPageSize());
    PageRequest request = PageRequest.of(page, size);
    Page<UUID> ids =
        user.staff()
            ? orders.findIdsByTenant(user.tenantId(), request)
            : orders.findIdsByTenantAndCustomer(user.tenantId(), user.userId(), request);
    Map<UUID, OrderEntity> loaded =
        orders.findWithLinesByIdIn(ids.getContent()).stream()
            .collect(Collectors.toMap(OrderEntity::getId, Function.identity()));
    List<OrderView> content =
        ids.getContent().stream()
            .map(id -> OrderView.from(Objects.requireNonNull(loaded.get(id))))
            .toList();
    return new OrderPage(content, page, size, ids.getTotalElements(), ids.getTotalPages());
  }

  /** Cancels a placed order, releases its stock and evicts it from the cache after commit. */
  @Transactional
  public OrderView cancel(CurrentUser user, UUID id) {
    OrderEntity order =
        orders
            .findByIdAndTenantId(id, user.tenantId())
            .filter(o -> user.canSee(o.getCustomerId()))
            .orElseThrow(() -> new OrderNotFoundException(id));
    if (order.cancel()) {
      // Released in SKU order, the order place() locks them in, so they cannot deadlock.
      for (OrderLineEntity line :
          order.getLines().stream()
              .sorted(Comparator.comparing(OrderLineEntity::getSku))
              .toList()) {
        products.release(user.tenantId(), line.getSku(), line.getQuantity());
      }
      OrderView view = OrderView.from(order);
      outbox.save(
          new OutboxEventEntity(
              UUID.randomUUID(),
              id,
              "OrderCancelled",
              json.writeValueAsString(view),
              clock.instant()));
    }
    // Evicted even when the order was already cancelled: a retry after a failed eviction clears it.
    reader.evict(user.tenantId(), id);
    return OrderView.from(order);
  }

  /**
   * Inserts the key now, not at commit, so a concurrent request with the same key that committed
   * first is reported here as a conflict the client can retry, instead of a server error.
   */
  private void claimKey(IdempotencyKeyEntity key) {
    try {
      idempotencyKeys.saveAndFlush(key);
    } catch (DataIntegrityViolationException e) {
      if (isKeyConflict(e)) {
        throw new IdempotencyKeyInUseException(key.getKey(), e);
      }
      throw e;
    }
  }

  /**
   * Holds the key's advisory lock until the transaction ends, waiting at most {@link
   * #KEY_LOCK_TIMEOUT}: a request queued behind a slow one for the same key gives up (409, retry)
   * instead of holding a pooled connection.
   */
  private void lockKey(String lock, String idempotencyKey) {
    String previous = idempotencyKeys.lockTimeout();
    idempotencyKeys.changeLockTimeout(KEY_LOCK_TIMEOUT.toMillis() + "ms");
    try {
      idempotencyKeys.lockKey(lock);
    } catch (PessimisticLockingFailureException e) {
      throw new IdempotencyKeyInUseException(idempotencyKey, e);
    }
    idempotencyKeys.changeLockTimeout(previous);
  }

  /** Whether the violation is the idempotency key's unique constraint, and nothing else. */
  static boolean isKeyConflict(Throwable e) {
    for (Throwable cause = e; cause != null; cause = cause.getCause()) {
      if (cause instanceof ConstraintViolationException violation
          && IdempotencyKeyEntity.UNIQUE_KEY.equals(violation.getConstraintName())) {
        return true;
      }
    }
    return false;
  }

  private BigDecimal reserve(CurrentUser user, PlaceOrderCommand.Item item) {
    ProductEntity product =
        products
            .findByTenantIdAndSku(user.tenantId(), item.sku())
            .orElseThrow(() -> new UnknownProductException(item.sku()));
    if (products.reserve(product.getId(), item.quantity()) == 0) {
      throw new InsufficientStockException(item.sku());
    }
    return product.getPrice();
  }

  private static String sha256(String text) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required by the Java platform", e);
    }
  }
}
