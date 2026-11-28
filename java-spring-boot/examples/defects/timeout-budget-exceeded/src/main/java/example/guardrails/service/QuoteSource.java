package example.guardrails.service;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

/** A remote quote source; it gives up after the timeout it is given. */
public interface QuoteSource {
  String quote(String sku, Duration timeout) throws TimeoutException;
}
