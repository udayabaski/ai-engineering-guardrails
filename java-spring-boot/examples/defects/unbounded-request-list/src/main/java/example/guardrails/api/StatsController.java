package example.guardrails.api;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class StatsController {
  @GetMapping("/stats/sum")
  public long sum(@RequestParam List<Long> values) {
    return values.stream().mapToLong(Long::longValue).sum();
  }
}
