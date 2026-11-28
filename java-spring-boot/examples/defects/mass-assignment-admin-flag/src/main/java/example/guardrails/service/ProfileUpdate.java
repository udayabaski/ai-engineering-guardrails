package example.guardrails.service;

/** Request body for updating one's own profile. */
public record ProfileUpdate(String displayName, String email, boolean admin) {}
