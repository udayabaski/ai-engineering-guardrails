package example.orders.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** The production task-executor configuration is bounded and finishes queued work on shutdown. */
class TaskExecutionConfigTest {
  private static ApplicationContextRunner withProductionTaskProperties() throws IOException {
    Properties properties = new Properties();
    try (InputStream in = new ClassPathResource("application.properties").getInputStream()) {
      properties.load(in);
    }
    String[] task =
        properties.stringPropertyNames().stream()
            .filter(name -> name.startsWith("spring.task.execution."))
            .map(name -> name + "=" + properties.getProperty(name))
            .toArray(String[]::new);
    return new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(TaskExecutionAutoConfiguration.class))
        .withPropertyValues(task);
  }

  @Test
  void executorIsBounded() throws IOException {
    withProductionTaskProperties()
        .run(context -> {
          ThreadPoolTaskExecutor executor = context.getBean(ThreadPoolTaskExecutor.class);
          assertThat(executor.getQueueCapacity()).isBetween(1, 1000);
          assertThat(executor.getMaxPoolSize()).isBetween(1, 64);
          assertThat(executor.getThreadNamePrefix()).isEqualTo("orders-async-");
        });
  }

  /**
   * Running and queued work both complete on shutdown. Spring already waits for running tasks
   * during context close; queued tasks are what await-termination protects.
   */
  @Test
  void shutdownCompletesRunningAndQueuedWork() throws IOException {
    int tasks = 10; // more than the core pool, so some wait in the queue
    AtomicInteger finished = new AtomicInteger();
    CountDownLatch started = new CountDownLatch(1);
    withProductionTaskProperties()
        .run(context -> {
          ThreadPoolTaskExecutor executor = context.getBean(ThreadPoolTaskExecutor.class);
          // Tasks finish only once shutdown has begun, so the result never depends on timing:
          // a graceful shutdown still runs the queued tasks; shutdownNow drops them first.
          CountDownLatch release = new CountDownLatch(1);
          for (int i = 0; i < tasks; i++) {
            executor.execute(() -> {
              started.countDown();
              try {
                release.await();
                finished.incrementAndGet();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
          }
          assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
          Thread releaser =
              Thread.ofPlatform()
                  .daemon()
                  .start(() -> {
                    while (!executor.getThreadPoolExecutor().isShutdown()) {
                      Thread.onSpinWait();
                    }
                    release.countDown();
                  });
          context.close();
          releaser.join(Duration.ofSeconds(5));
        });
    assertThat(finished.get()).as("tasks completed before shutdown finished").isEqualTo(tasks);
  }
}
