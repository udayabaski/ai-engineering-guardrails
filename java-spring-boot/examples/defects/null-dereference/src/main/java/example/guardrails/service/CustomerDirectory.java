package example.guardrails.service;

import java.util.Map;

/** Looks up customer email domains. */
public final class CustomerDirectory {
  private final Map<String, String> emails;

  public CustomerDirectory(Map<String, String> emails) {
    this.emails = Map.copyOf(emails);
  }

  public String emailDomain(String customerId) {
    String email = emails.get(customerId);
    return email.substring(email.indexOf('@') + 1);
  }
}
