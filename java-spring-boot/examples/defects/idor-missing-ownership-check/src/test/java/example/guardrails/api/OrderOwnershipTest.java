package example.guardrails.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.web.context.WebApplicationContext;

/** Cross-customer access test: authentication alone does not establish authorization. */
@SpringBootTest
class OrderOwnershipTest {
  @Autowired private WebApplicationContext context;
  private MockMvcTester mvc;

  @BeforeEach
  void setUp() {
    mvc = MockMvcTester.from(context);
  }

  @Test
  void ownerCanReadOrder() {
    assertThat(mvc.get().uri("/orders/1").header("X-Customer-Id", "alice")).hasStatusOk();
  }

  @Test
  void otherCustomerCannotReadOrder() {
    assertThat(mvc.get().uri("/orders/2").header("X-Customer-Id", "alice"))
        .hasStatus(HttpStatus.NOT_FOUND);
  }
}
