package example.orders;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.core.Ordered;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Order management reference service. */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableAsync
// The cache advice wraps the transaction advice: a cached read never opens a transaction or holds a
// connection, and a failed cache get or put reaches CacheErrorPolicy instead of afterCommit.
@EnableCaching(order = Ordered.HIGHEST_PRECEDENCE)
@EnableScheduling
public class OrderServiceApplication {
  public static void main(String[] args) {
    SpringApplication.run(OrderServiceApplication.class, args);
  }
}
