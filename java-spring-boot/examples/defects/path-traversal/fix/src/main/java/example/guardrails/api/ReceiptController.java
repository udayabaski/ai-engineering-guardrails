package example.guardrails.api;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class ReceiptController {
  private final Path receipts;

  public ReceiptController(@Value("${receipts.dir:${java.io.tmpdir}/receipts}") Path receipts) {
    this.receipts = receipts.toAbsolutePath().normalize();
  }

  @GetMapping("/receipts")
  public String receipt(@RequestParam String name) throws IOException {
    Path file = receipts.resolve(name).normalize();
    if (!file.startsWith(receipts) || !Files.isRegularFile(file)) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
    return Files.readString(file);
  }
}
