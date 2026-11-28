package example.orders.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Typed, validated configuration: an invalid value stops the application at startup. */
@Validated
@ConfigurationProperties("orders")
public record OrdersProperties(
    @NotBlank @Pattern(regexp = "[A-Z]{3}") String currency,
    @Min(1) @Max(500) int maxPageSize,
    @Valid @NotNull Notification notification,
    @Valid @NotNull Topics topics) {

  /** Outbound notification service. Both timeouts are required: no call may wait forever. */
  public record Notification(
      @NotNull URI baseUrl, @NotNull Duration connectTimeout, @NotNull Duration readTimeout) {}

  /** Kafka topic names. */
  public record Topics(@NotBlank String orders, @NotBlank String payments) {}
}
