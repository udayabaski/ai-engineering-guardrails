package example.guardrails.service;

/** A user account. */
public final class Account {
  private String displayName = "";
  private String email = "";
  private boolean admin;

  public String displayName() {
    return displayName;
  }

  public String email() {
    return email;
  }

  public boolean isAdmin() {
    return admin;
  }

  void setDisplayName(String displayName) {
    this.displayName = displayName;
  }

  void setEmail(String email) {
    this.email = email;
  }

  void setAdmin(boolean admin) {
    this.admin = admin;
  }
}
