package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Internal and non-allowlisted hosts are refused before any connection is made. */
class ImageFetcherTest {
  @ParameterizedTest
  @ValueSource(strings = {"http://127.0.0.1:1/admin", "http://169.254.169.254/latest/meta-data/", "https://evil.example/x.png"})
  void refusesHostsOutsideTheAllowlist(String url) {
    assertThatThrownBy(() -> new ImageFetcher().fetch(url)).isInstanceOf(IllegalArgumentException.class);
  }
}
