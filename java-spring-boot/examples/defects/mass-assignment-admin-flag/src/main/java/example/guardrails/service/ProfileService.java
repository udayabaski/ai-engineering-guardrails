package example.guardrails.service;

/** Applies profile updates. */
public final class ProfileService {
  private ProfileService() {}

  public static void apply(Account account, ProfileUpdate update) {
    account.setDisplayName(update.displayName());
    account.setEmail(update.email());
    account.setAdmin(update.admin());
  }
}
