package example.guardrails.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.web.context.WebApplicationContext;

/** Boots the full application context (also proves it starts) and exercises the HTTP contract. */
@SpringBootTest
class PriceControllerTest {
  @Autowired private WebApplicationContext context;
  private MockMvcTester mvc;

  @BeforeEach
  void setUp() {
    mvc = MockMvcTester.from(context);
  }

  @Test
  void returnsSubtotal() {
    assertThat(mvc.get().uri("/subtotal?unitPriceCents=200&quantity=3"))
        .hasStatusOk()
        .bodyText()
        .isEqualTo("600");
  }

  @Test
  void acceptsUpperBounds() {
    assertThat(mvc.get().uri("/subtotal?unitPriceCents=100000000&quantity=10000"))
        .hasStatusOk()
        .bodyText()
        .isEqualTo("1000000000000");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "unitPriceCents=200&quantity=-1",
        "unitPriceCents=-1&quantity=3",
        "unitPriceCents=200",
        "quantity=3",
        "unitPriceCents=abc&quantity=3",
        "unitPriceCents=100000001&quantity=1",
        "unitPriceCents=1&quantity=10001",
        "unitPriceCents=9223372036854775807&quantity=2"
      })
  void rejectsInvalidInputWithProblemDetail(String query) {
    assertThat(mvc.get().uri("/subtotal?" + query))
        .hasStatus(HttpStatus.BAD_REQUEST)
        .hasContentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON);
  }
}
