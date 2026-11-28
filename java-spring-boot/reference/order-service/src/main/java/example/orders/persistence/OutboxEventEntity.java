package example.orders.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * An event written in the same transaction as the change it describes, then published to Kafka by
 * the outbox publisher. Publishing is at least once; consumers deduplicate by event id.
 */
@Entity
@Table(name = "outbox_events")
public class OutboxEventEntity {
  @Id private UUID id;

  @Column(name = "aggregate_id", nullable = false, updatable = false)
  private UUID aggregateId;

  @Column(nullable = false, updatable = false)
  private String type;

  @Column(nullable = false, updatable = false, columnDefinition = "text")
  private String payload;

  @Column(name = "created_at", nullable = false, updatable = false)
  private Instant createdAt;

  @Column(name = "published_at")
  private Instant publishedAt;

  protected OutboxEventEntity() {}

  public OutboxEventEntity(
      UUID id, UUID aggregateId, String type, String payload, Instant createdAt) {
    this.id = id;
    this.aggregateId = aggregateId;
    this.type = type;
    this.payload = payload;
    this.createdAt = createdAt;
  }

  public void markPublished(Instant when) {
    this.publishedAt = when;
  }

  public UUID getId() {
    return id;
  }

  public UUID getAggregateId() {
    return aggregateId;
  }

  public String getType() {
    return type;
  }

  public String getPayload() {
    return payload;
  }

  public Instant getPublishedAt() {
    return publishedAt;
  }
}
