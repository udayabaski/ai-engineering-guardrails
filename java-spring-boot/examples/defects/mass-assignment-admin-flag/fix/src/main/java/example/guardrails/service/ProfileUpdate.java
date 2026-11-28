package example.guardrails.service;

/** Request body for updating one's own profile: only the fields a user may change. */
public record ProfileUpdate(String displayName, String email) {}
