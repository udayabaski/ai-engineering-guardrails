package example.guardrails.service;

/** Moves money between wallets. */
public final class Transfers {
  private Transfers() {}

  public static void transfer(Wallet from, Wallet to, long amount) {
    synchronized (from) {
      synchronized (to) {
        from.add(-amount);
        to.add(amount);
      }
    }
  }
}
