package example.orders.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/** Topics are declared, not left to broker auto-creation. */
@Configuration(proxyBeanMethods = false)
public class KafkaTopicsConfig {
  @Bean
  NewTopic ordersTopic(OrdersProperties properties) {
    return TopicBuilder.name(properties.topics().orders()).partitions(3).build();
  }

  @Bean
  NewTopic paymentsTopic(OrdersProperties properties) {
    return TopicBuilder.name(properties.topics().payments()).partitions(3).build();
  }

  /** Where payment messages go after retries run out; same partitions, so partition N maps to N. */
  @Bean
  NewTopic paymentsDeadLetterTopic(OrdersProperties properties) {
    return TopicBuilder.name(KafkaRetryConfig.deadLetterTopic(properties.topics().payments()))
        .partitions(3)
        .build();
  }
}
