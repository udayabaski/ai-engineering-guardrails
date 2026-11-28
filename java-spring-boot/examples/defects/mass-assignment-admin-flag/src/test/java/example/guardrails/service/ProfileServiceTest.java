package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** A request body cannot grant privileges, whatever fields it contains. */
class ProfileServiceTest {
  // Spring Boot's mapper ignores unknown properties, as here.
  private final JsonMapper json =
      JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

  @Test
  void adminFlagInTheRequestIsIgnored() {
    ProfileUpdate update =
        json.readValue("{\"displayName\":\"Mallory\",\"email\":\"m@example.com\",\"admin\":true}", ProfileUpdate.class);
    Account account = new Account();
    ProfileService.apply(account, update);
    assertThat(account.isAdmin()).isFalse();
    assertThat(account.displayName()).isEqualTo("Mallory");
  }
}
