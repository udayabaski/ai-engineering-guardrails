package example.orders.service;

import java.util.UUID;

/** Published inside the placing transaction; listeners run after it commits. */
public record OrderPlacedEvent(UUID orderId, String tenantId) {}
