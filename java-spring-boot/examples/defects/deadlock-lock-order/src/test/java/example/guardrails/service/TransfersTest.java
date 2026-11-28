package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Opposite transfers running concurrently complete and conserve money. */
class TransfersTest {
  @Test
  void oppositeTransfersDoNotDeadlock() throws InterruptedException {
    Wallet a = new Wallet(1, 1_000_000);
    Wallet b = new Wallet(2, 1_000_000);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(2);
    for (Wallet[] pair : new Wallet[][] {{a, b}, {b, a}}) {
      Thread thread =
          new Thread(() -> {
                try {
                  start.await();
                  for (int i = 0; i < 200_000; i++) {
                    Transfers.transfer(pair[0], pair[1], 1);
                  }
                  done.countDown();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              });
      thread.setDaemon(true); // a deadlocked thread must not keep the JVM alive
      thread.start();
    }
    start.countDown();
    assertThat(done.await(10, TimeUnit.SECONDS)).as("transfers finished (no deadlock)").isTrue();
    assertThat(a.balance() + b.balance()).isEqualTo(2_000_000);
  }
}
