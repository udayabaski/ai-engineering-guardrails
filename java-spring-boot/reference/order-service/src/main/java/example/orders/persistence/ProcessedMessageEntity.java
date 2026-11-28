package example.orders.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** Ids of consumed messages: the primary key makes a second delivery a no-op. */
@Entity
@Table(name = "processed_messages")
public class ProcessedMessageEntity {
  @Id
  @Column(name = "message_id")
  private String messageId;

  @Column(name = "processed_at", nullable = false, updatable = false)
  private Instant processedAt;

  protected ProcessedMessageEntity() {}

  public ProcessedMessageEntity(String messageId, Instant processedAt) {
    this.messageId = messageId;
    this.processedAt = processedAt;
  }
}
