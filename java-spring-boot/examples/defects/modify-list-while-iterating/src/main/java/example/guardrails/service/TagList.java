package example.guardrails.service;

import java.util.ArrayList;
import java.util.List;

/** Cleans user-entered tags. */
public final class TagList {
  private TagList() {}

  public static List<String> withoutBlank(List<String> tags) {
    List<String> result = new ArrayList<>(tags);
    for (String tag : result) {
      if (tag.isBlank()) {
        result.remove(tag);
      }
    }
    return result;
  }
}
