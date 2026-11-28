package example.guardrails.service;

/** A wallet with a balance; identified by a stable id. */
public final class Wallet {
  private final long id;
  private long balance;

  public Wallet(long id, long balance) {
    this.id = id;
    this.balance = balance;
  }

  public long id() {
    return id;
  }

  public synchronized long balance() {
    return balance;
  }

  void add(long amount) {
    balance += amount;
  }
}
