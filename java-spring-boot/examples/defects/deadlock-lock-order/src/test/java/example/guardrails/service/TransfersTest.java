package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Opposite transfers running concurrently complete and conserve money.
 *
 * <p>The interleaving is forced, not left to chance: the first thread holds wallet a, the opposite
 * transfer (b to a) starts and blocks, and only then does the first thread transfer a to b. With
 * locks taken in a consistent order, the opposite transfer is waiting for a while holding nothing,
 * so both finish. With source-then-destination locking it already holds b, so the two deadlock on
 * every run.
 */
class TransfersTest {
  @Test
  void oppositeTransfersDoNotDeadlock() throws InterruptedException {
    Wallet a = new Wallet(1, 1_000);
    Wallet b = new Wallet(2, 1_000);
    CountDownLatch holdingA = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(2);

    Thread opposite =
        new Thread(() -> {
          Transfers.transfer(b, a, 1);
          done.countDown();
        });
    opposite.setDaemon(true); // a deadlocked thread must not keep the JVM alive

    Thread first =
        new Thread(() -> {
          synchronized (a) {
            holdingA.countDown();
            awaitBlocked(opposite);
            Transfers.transfer(a, b, 1);
          }
          done.countDown();
        });
    first.setDaemon(true);

    first.start();
    assertThat(holdingA.await(5, TimeUnit.SECONDS)).isTrue();
    opposite.start();

    assertThat(done.await(5, TimeUnit.SECONDS)).as("transfers finished (no deadlock)").isTrue();
    assertThat(a.balance() + b.balance()).isEqualTo(2_000);
  }

  /** Waits until {@code thread} is blocked on a monitor, i.e. inside the transfer. */
  private static void awaitBlocked(Thread thread) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (thread.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
  }
}
