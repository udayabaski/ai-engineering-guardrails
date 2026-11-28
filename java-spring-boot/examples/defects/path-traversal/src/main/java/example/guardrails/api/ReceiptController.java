package example.guardrails.api;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReceiptController {
  private final Path receipts;

  public ReceiptController(@Value("${receipts.dir:${java.io.tmpdir}/receipts}") Path receipts) {
    this.receipts = receipts;
  }

  @GetMapping("/receipts")
  public String receipt(@RequestParam String name) throws IOException {
    return Files.readString(receipts.resolve(name));
  }
}
