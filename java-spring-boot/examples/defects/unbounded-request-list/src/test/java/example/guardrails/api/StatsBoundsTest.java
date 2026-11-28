package example.guardrails.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.web.context.WebApplicationContext;

/** Abuse case: request size is bounded, so one caller cannot make the server do unbounded work. */
@SpringBootTest
class StatsBoundsTest {
  @Autowired private WebApplicationContext context;
  private MockMvcTester mvc;

  @BeforeEach
  void setUp() {
    mvc = MockMvcTester.from(context);
  }

  @Test
  void sumsValues() {
    assertThat(mvc.get().uri("/stats/sum?values=1,2,3")).hasStatusOk().bodyText().isEqualTo("6");
  }

  @Test
  void rejectsOversizedRequest() {
    String values =
        IntStream.range(0, 10_000).mapToObj(Integer::toString).collect(Collectors.joining(","));
    assertThat(mvc.get().uri("/stats/sum?values=" + values)).hasStatus(HttpStatus.BAD_REQUEST);
  }
}
