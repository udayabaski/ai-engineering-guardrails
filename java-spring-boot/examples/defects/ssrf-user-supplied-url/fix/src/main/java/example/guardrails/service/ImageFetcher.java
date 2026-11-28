package example.guardrails.service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.Set;

/** Downloads product images, only over HTTPS and only from the image CDN. */
public final class ImageFetcher {
  private static final Set<String> ALLOWED_HOSTS = Set.of("images.example.com");

  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

  public byte[] fetch(String url) throws IOException, InterruptedException {
    URI uri = URI.create(url);
    String host = uri.getHost();
    if (!"https".equals(uri.getScheme()) || host == null || !ALLOWED_HOSTS.contains(host)) {
      throw new IllegalArgumentException("URL not allowed: " + uri);
    }
    HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).build();
    return http.send(request, BodyHandlers.ofByteArray()).body();
  }
}
