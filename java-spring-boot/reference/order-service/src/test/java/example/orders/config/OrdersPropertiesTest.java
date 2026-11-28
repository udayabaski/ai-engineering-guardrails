package example.orders.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.context.annotation.Configuration;

/** Invalid configuration must stop the application at startup, not fail later at runtime. */
class OrdersPropertiesTest {
  private static final String[] VALID = {
    "orders.currency=EUR",
    "orders.max-page-size=100",
    "orders.notification.base-url=http://localhost:8089",
    "orders.notification.connect-timeout=1s",
    "orders.notification.read-timeout=2s",
    "orders.topics.orders=orders.events",
    "orders.topics.payments=payments.events"
  };

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(OrdersProperties.class)
  static class PropertiesOnly {}

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
          .withUserConfiguration(PropertiesOnly.class)
          .withPropertyValues(VALID);

  @Test
  void validConfigurationBinds() {
    runner.run(context ->
        assertThat(context.getBean(OrdersProperties.class).maxPageSize()).isEqualTo(100));
  }

  @Test
  void pageSizeOfZeroIsRejectedAtStartup() {
    runner
        .withPropertyValues("orders.max-page-size=0")
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void invalidCurrencyIsRejectedAtStartup() {
    runner
        .withPropertyValues("orders.currency=euro")
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void missingTimeoutIsRejectedAtStartup() {
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
        .withUserConfiguration(PropertiesOnly.class)
        .withPropertyValues(
            "orders.currency=EUR",
            "orders.max-page-size=100",
            "orders.notification.base-url=http://localhost:8089",
            "orders.notification.connect-timeout=1s",
            "orders.topics.orders=a",
            "orders.topics.payments=b")
        .run(context -> assertThat(context).hasFailed());
  }
}
