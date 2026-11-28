package example.orders.service;

import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

/** Tags attached to an incoming request. */
public final class RequestTags {
  private final MultiValueMap<String, String> tags;

  public RequestTags(MultiValueMap<String, String> tags) {
    this.tags = new LinkedMultiValueMap<>(tags);
  }

  public boolean has(String key) {
    return tags.containsKey(key);
  }
}
