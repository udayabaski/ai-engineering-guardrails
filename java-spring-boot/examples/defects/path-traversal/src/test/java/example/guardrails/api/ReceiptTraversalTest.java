package example.guardrails.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.web.context.WebApplicationContext;

/** A file name from the request must not escape the receipts directory. */
@SpringBootTest
class ReceiptTraversalTest {
  @TempDir static Path root;

  @Autowired private WebApplicationContext context;
  private MockMvcTester mvc;

  @DynamicPropertySource
  static void receiptsDir(DynamicPropertyRegistry registry) throws IOException {
    Path receipts = Files.createDirectories(root.resolve("receipts"));
    Files.writeString(receipts.resolve("r1.txt"), "receipt 1");
    Files.writeString(root.resolve("secret.txt"), "top secret");
    registry.add("receipts.dir", receipts::toString);
  }

  @BeforeEach
  void setUp() {
    mvc = MockMvcTester.from(context);
  }

  @Test
  void servesReceipt() {
    assertThat(mvc.get().uri("/receipts?name=r1.txt"))
        .hasStatusOk()
        .bodyText()
        .isEqualTo("receipt 1");
  }

  @Test
  void rejectsTraversal() {
    assertThat(mvc.get().uri("/receipts?name=../secret.txt")).hasStatus(HttpStatus.NOT_FOUND);
  }
}
