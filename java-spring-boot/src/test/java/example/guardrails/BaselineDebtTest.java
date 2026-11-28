package example.guardrails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Ratchet for baseline mode (docs/adoption.md): the findings recorded in config/baseline/ are
 * tracked debt. Adding to them fails; fixing some also fails until debt.json records the lower
 * number, so the debt can only go down. Skipped when the project has no baseline.
 */
class BaselineDebtTest {
  private static final Path BASELINE = Path.of("config/baseline");

  @Test
  void recordedDebtNeverGrowsAndReductionsAreLockedIn() throws IOException {
    assumeTrue(Files.isDirectory(BASELINE), "no baseline: the project has no tracked debt");
    JsonNode debt =
        JsonMapper.builder().build().readTree(Files.readString(BASELINE.resolve("debt.json")));
    long spotbugs =
        Pattern.compile("<BugInstance ")
            .matcher(Files.readString(BASELINE.resolve("spotbugs-baseline.xml")))
            .results()
            .count();
    long pmd =
        Files.readAllLines(BASELINE.resolve("pmd-baseline.properties")).stream()
            .filter(line -> !line.isBlank() && !line.startsWith("#"))
            .mapToLong(line -> line.substring(line.indexOf('=') + 1).split(",").length)
            .sum();
    assertThat(spotbugs)
        .as("SpotBugs baseline entries (debt.json records %s)", debt.get("spotbugs"))
        .isEqualTo(debt.get("spotbugs").asLong());
    assertThat(pmd)
        .as("PMD baseline entries (debt.json records %s)", debt.get("pmd"))
        .isEqualTo(debt.get("pmd").asLong());
  }
}
