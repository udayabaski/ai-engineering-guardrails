package example.guardrails.service;

import java.util.Map;
import java.util.Optional;

/** Looks up customer email domains. */
public final class CustomerDirectory {
  private final Map<String, String> emails;

  public CustomerDirectory(Map<String, String> emails) {
    this.emails = Map.copyOf(emails);
  }

  public Optional<String> emailDomain(String customerId) {
    String email = emails.get(customerId);
    if (email == null) {
      return Optional.empty();
    }
    return Optional.of(email.substring(email.indexOf('@') + 1));
  }
}
