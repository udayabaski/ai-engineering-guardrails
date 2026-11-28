package example.orders.api;

import example.orders.service.CurrentUser;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/** Builds the caller from the JWT: subject, {@code tenant} claim and roles. */
final class CurrentUsers {
  private CurrentUsers() {}

  static CurrentUser from(JwtAuthenticationToken token) {
    String tenant = token.getToken().getClaimAsString("tenant");
    if (tenant == null || tenant.isBlank()) {
      throw new AccessDeniedException("token has no tenant");
    }
    boolean staff =
        token.getAuthorities().stream().anyMatch(a -> "ROLE_STAFF".equals(a.getAuthority()));
    return new CurrentUser(token.getName(), tenant, staff);
  }
}
