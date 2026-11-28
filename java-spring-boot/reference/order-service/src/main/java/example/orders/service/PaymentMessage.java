package example.orders.service;

import java.math.BigDecimal;
import java.util.UUID;

/** A payment event from the payments topic. {@code messageId} is unique per payment. */
public record PaymentMessage(String messageId, String tenantId, UUID orderId, BigDecimal amount) {}
