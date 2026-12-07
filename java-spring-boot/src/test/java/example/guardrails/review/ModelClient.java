package example.guardrails.review;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A model behind any vendor, as the independent reviewers use it: a system prompt and a
 * conversation in, the model's text out. No tools are offered, so a reviewer cannot act on what it
 * reads. Built in: {@code anthropic} (Messages API), {@code openai} (Chat Completions, and any
 * server compatible with it through {@code base_url}: Azure OpenAI, Mistral, Ollama, vLLM and
 * others), {@code gemini} (Gemini API), and {@code command}, a program you configure that reads the
 * request as JSON on stdin and prints the model's text, for anything else.
 *
 * <p>Plain JDK HTTP, no vendor SDK: the harness runs inside the review gate, whose classpath stays
 * small and code-owned.
 */
interface ModelClient {
  JsonMapper JSON = JsonMapper.builder().build();

  /** One turn of the conversation: role {@code user} or {@code assistant}. */
  record Message(String role, String text) {}

  /** Where a request goes and how; {@code apiKey} may be blank for the command provider. */
  record Settings(
      String provider,
      String model,
      String baseUrl,
      String apiKey,
      String effort,
      int maxOutputTokens,
      List<String> command,
      Duration timeout) {}

  /** The HTTP exchange, replaceable in tests. Returns the status and body. */
  @FunctionalInterface
  interface Transport {
    Response post(URI uri, Map<String, String> headers, String body, Duration timeout)
        throws IOException, InterruptedException;
  }

  record Response(int status, String body) {}

  /** A failure the caller reports as "the reviewer did not run", never as a review. */
  final class ModelException extends Exception {
    private static final long serialVersionUID = 1L;

    ModelException(String message) {
      super(message);
    }
  }

  Set<String> PROVIDERS = Set.of("anthropic", "openai", "gemini", "command");

  long MAX_ANSWER_BYTES = 2_000_000;

  String complete(String system, List<Message> messages) throws ModelException;

  static ModelClient of(Settings settings, Transport transport) {
    return switch (settings.provider()) {
      case "anthropic" -> (system, messages) -> anthropic(settings, transport, system, messages);
      case "openai" -> (system, messages) -> openai(settings, transport, system, messages);
      case "gemini" -> (system, messages) -> gemini(settings, transport, system, messages);
      case "command" -> (system, messages) -> command(settings, system, messages);
      default ->
          throw new IllegalArgumentException(
              "unknown provider " + settings.provider() + "; one of " + PROVIDERS);
    };
  }

  /**
   * The real network. The timeout bounds the whole exchange, body included, and the call is
   * interruptible, so the run's deadline can stop it.
   */
  static Transport http() {
    HttpClient client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    return (uri, headers, body, timeout) -> {
      HttpRequest.Builder request =
          HttpRequest.newBuilder(uri)
              .timeout(timeout)
              .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
      headers.forEach(request::header);
      var future =
          client.sendAsync(
              request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      try {
        HttpResponse<String> response = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        return new Response(response.statusCode(), response.body());
      } catch (java.util.concurrent.TimeoutException e) {
        future.cancel(true);
        throw new java.net.http.HttpTimeoutException("no complete answer within " + timeout);
      } catch (java.util.concurrent.ExecutionException e) {
        throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
      } catch (InterruptedException e) {
        future.cancel(true);
        throw e;
      }
    };
  }

  private static String anthropic(
      Settings s, Transport transport, String system, List<Message> messages)
      throws ModelException {
    ObjectNode body = JSON.createObjectNode();
    body.put("model", s.model());
    body.put("max_tokens", s.maxOutputTokens());
    body.put("system", system);
    if (!s.effort().isBlank()) {
      body.putObject("output_config").put("effort", s.effort());
    }
    ArrayNode turns = body.putArray("messages");
    messages.forEach(m -> turns.addObject().put("role", m.role()).put("content", m.text()));
    JsonNode reply =
        post(
            s,
            transport,
            base(s, "https://api.anthropic.com") + "/v1/messages",
            Map.of(
                "x-api-key", s.apiKey(),
                "anthropic-version", "2026-10-21",
                "content-type", "application/json"),
            body);
    String stop = reply.path("stop_reason").asString("");
    if (!"end_turn".equals(stop)) {
      throw new ModelException(
          "anthropic: the model stopped with " + (stop.isBlank() ? "no stop reason" : stop));
    }
    StringBuilder text = new StringBuilder();
    reply
        .path("content")
        .forEach(block -> {
          if ("text".equals(block.path("type").asString())) {
            text.append(block.path("text").asString(""));
          }
        });
    return text.toString();
  }

  private static String openai(
      Settings s, Transport transport, String system, List<Message> messages)
      throws ModelException {
    ObjectNode body = JSON.createObjectNode();
    body.put("model", s.model());
    body.put("max_completion_tokens", s.maxOutputTokens());
    body.putObject("response_format").put("type", "json_object");
    if (!s.effort().isBlank()) {
      body.put("reasoning_effort", s.effort());
    }
    ArrayNode turns = body.putArray("messages");
    turns.addObject().put("role", "system").put("content", system);
    messages.forEach(m -> turns.addObject().put("role", m.role()).put("content", m.text()));
    JsonNode reply =
        post(
            s,
            transport,
            base(s, "https://api.openai.com/v1") + "/chat/completions",
            Map.of("authorization", "Bearer " + s.apiKey(), "content-type", "application/json"),
            body);
    JsonNode choice = reply.path("choices").path(0);
    String finish = choice.path("finish_reason").asString("");
    if (!"stop".equals(finish)) {
      throw new ModelException(
          "openai: the model stopped with " + (finish.isBlank() ? "no finish reason" : finish));
    }
    return choice.at("/message/content").asString("");
  }

  private static String gemini(
      Settings s, Transport transport, String system, List<Message> messages)
      throws ModelException {
    ObjectNode body = JSON.createObjectNode();
    body.putObject("systemInstruction").putArray("parts").addObject().put("text", system);
    ArrayNode turns = body.putArray("contents");
    messages.forEach(m ->
        turns
            .addObject()
            .put("role", "assistant".equals(m.role()) ? "model" : "user")
            .putArray("parts")
            .addObject()
            .put("text", m.text()));
    body.putObject("generationConfig")
        .put("responseMimeType", "application/json")
        .put("maxOutputTokens", s.maxOutputTokens());
    JsonNode reply =
        post(
            s,
            transport,
            base(s, "https://generativelanguage.googleapis.com/v1beta")
                + "/models/"
                + s.model()
                + ":generateContent",
            Map.of("x-goog-api-key", s.apiKey(), "content-type", "application/json"),
            body);
    JsonNode candidate = reply.path("candidates").path(0);
    if (candidate.isMissingNode()) {
      throw new ModelException(
          "gemini: no candidate (prompt blocked: "
              + reply.at("/promptFeedback/blockReason").asString("no reason given")
              + ")");
    }
    String finish = candidate.path("finishReason").asString("");
    if (!"STOP".equals(finish)) {
      throw new ModelException(
          "gemini: the model stopped with " + (finish.isBlank() ? "no finish reason" : finish));
    }
    StringBuilder text = new StringBuilder();
    candidate.at("/content/parts").forEach(p -> text.append(p.path("text").asString("")));
    return text.toString();
  }

  /**
   * Runs the configured program with the request as JSON on stdin ({@code model}, {@code system},
   * {@code messages}) and takes its stdout as the model's text. The API key, if any, is passed in
   * AI_REVIEW_API_KEY; the program is configured in guardrails.yaml, which CI reads from the base
   * commit.
   */
  private static String command(Settings s, String system, List<Message> messages)
      throws ModelException {
    if (s.command().isEmpty()) {
      throw new ModelException("command: review.independent.command is empty");
    }
    ObjectNode request = JSON.createObjectNode();
    request.put("model", s.model());
    request.put("system", system);
    ArrayNode turns = request.putArray("messages");
    messages.forEach(m -> turns.addObject().put("role", m.role()).put("content", m.text()));
    Path input = null;
    Path output = null;
    Process process = null;
    try {
      // Files, not pipes: a program that never reads its input or never closes its output cannot
      // block the harness, and waitFor bounds the whole exchange.
      input = Files.createTempFile("ai-review-request", ".json");
      output = Files.createTempFile("ai-review-answer", ".txt");
      Files.writeString(input, request.toString());
      ProcessBuilder builder = new ProcessBuilder(s.command());
      builder.environment().put("AI_REVIEW_API_KEY", s.apiKey());
      builder.redirectInput(input.toFile());
      builder.redirectOutput(output.toFile());
      builder.redirectError(ProcessBuilder.Redirect.DISCARD);
      process = builder.start();
      if (!process.waitFor(s.timeout().toMillis(), TimeUnit.MILLISECONDS)) {
        throw new ModelException("command: no answer within " + s.timeout());
      }
      if (process.exitValue() != 0) {
        throw new ModelException("command: exited with " + process.exitValue());
      }
      if (Files.size(output) > MAX_ANSWER_BYTES) {
        throw new ModelException("command: answer larger than " + MAX_ANSWER_BYTES + " bytes");
      }
      return Files.readString(output);
    } catch (IOException e) {
      throw new ModelException("command: " + scrub(e.getMessage(), s.apiKey()));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ModelException("command: interrupted");
    } finally {
      if (process != null) {
        // The whole tree: a wrapper script's children hold the key in their environment too.
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        if (process.isAlive()) {
          process.destroyForcibly();
        }
      }
      for (Path file : new Path[] {input, output}) {
        if (file != null) {
          try {
            Files.deleteIfExists(file);
          } catch (IOException e) {
            // a temporary file left behind is harmless
          }
        }
      }
    }
  }

  private static String base(Settings s, String fallback) {
    String url = s.baseUrl().isBlank() ? fallback : s.baseUrl();
    return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
  }

  /**
   * Posts with up to two retries on 408, 429, 5xx and connection errors (backing off 5 and 20
   * seconds); any other status fails at once. Error bodies are cut short and never include the
   * request, which holds the key only in a header.
   */
  private static JsonNode post(
      Settings s, Transport transport, String url, Map<String, String> headers, ObjectNode body)
      throws ModelException {
    URI uri = URI.create(url);
    if (!"https".equals(uri.getScheme())
        && !List.of("localhost", "127.0.0.1").contains(uri.getHost())) {
      throw new ModelException(s.provider() + ": base_url must be https (or localhost): " + url);
    }
    List<String> failures = new ArrayList<>();
    long[] backoff = {5, 20};
    for (int attempt = 0; ; attempt++) {
      try {
        Response response = transport.post(uri, headers, body.toString(), s.timeout());
        if (response.status() == 200) {
          return JSON.readTree(response.body());
        }
        failures.add("HTTP " + response.status() + ": " + abbreviate(response.body()));
        int status = response.status();
        if (status != 408 && status != 429 && status < 500) {
          break;
        }
      } catch (IOException e) {
        failures.add(e.getClass().getSimpleName() + ": " + abbreviate(e.getMessage()));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new ModelException(s.provider() + ": interrupted (deadline)");
      } catch (IllegalArgumentException e) {
        // The JDK quotes a rejected header value, which may be the key: never repeat its message.
        throw new ModelException(s.provider() + ": the request could not be built (check the key)");
      } catch (RuntimeException e) { // a 200 whose body is not JSON
        failures.add("unreadable response: " + abbreviate(e.getMessage()));
        break;
      }
      if (attempt >= backoff.length) {
        break;
      }
      sleep(backoff[attempt]);
    }
    throw new ModelException(
        s.provider() + " " + s.model() + ": " + scrub(String.join("; ", failures), s.apiKey()));
  }

  private static void sleep(long seconds) {
    if (Boolean.getBoolean("ai-review.no-backoff")) {
      return;
    }
    try {
      Thread.sleep(Duration.ofSeconds(seconds));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** The text with every occurrence of the key removed (a server may echo it back). */
  static String scrub(String text, String key) {
    String safe = text == null ? "" : text;
    return key == null || key.length() < 4 ? safe : safe.replace(key, "[key]");
  }

  private static String abbreviate(String text) {
    String flat = text == null ? "" : text.replaceAll("\\s+", " ").strip();
    return flat.length() > 300 ? flat.substring(0, 300) + "..." : flat;
  }

  static String normalise(String provider) {
    return provider.strip().toLowerCase(Locale.ROOT);
  }
}
