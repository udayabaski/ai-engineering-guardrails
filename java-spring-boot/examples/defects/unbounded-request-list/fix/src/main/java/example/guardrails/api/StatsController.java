package example.guardrails.api;

import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class StatsController {
  public static final int MAX_VALUES = 1_000;

  @GetMapping("/stats/sum")
  public long sum(@RequestParam @Size(max = MAX_VALUES) List<Long> values) {
    return values.stream().mapToLong(Long::longValue).sum();
  }
}
