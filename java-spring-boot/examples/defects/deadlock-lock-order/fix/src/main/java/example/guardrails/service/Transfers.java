package example.guardrails.service;

/** Moves money between wallets. Locks are always taken in id order, so transfers cannot deadlock. */
public final class Transfers {
  private Transfers() {}

  public static void transfer(Wallet from, Wallet to, long amount) {
    Wallet first = from.id() < to.id() ? from : to;
    Wallet second = first == from ? to : from;
    synchronized (first) {
      synchronized (second) {
        from.add(-amount);
        to.add(amount);
      }
    }
  }
}
