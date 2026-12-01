package example.orders.api;

import example.orders.service.IdempotencyConflictException;
import example.orders.service.IdempotencyKeyInUseException;
import example.orders.service.InsufficientStockException;
import example.orders.service.InventoryImportException;
import example.orders.service.OrderNotFoundException;
import example.orders.service.UnknownProductException;
import java.net.URI;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps domain exceptions to RFC 9457 problem details. */
@RestControllerAdvice
public class ApiExceptionHandler {
  @ExceptionHandler(OrderNotFoundException.class)
  ProblemDetail notFound(OrderNotFoundException e) {
    return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
  }

  /** Final: nothing was placed; retrying the same request fails the same way. */
  static final URI OUT_OF_STOCK = URI.create("urn:orders:problem:out-of-stock");

  /** Retryable: another request with the same key is placing the order; a retry replays it. */
  static final URI KEY_IN_USE = URI.create("urn:orders:problem:idempotency-key-in-use");

  @ExceptionHandler(InsufficientStockException.class)
  ProblemDetail insufficientStock(InsufficientStockException e) {
    ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    problem.setType(OUT_OF_STOCK);
    problem.setTitle("Out of stock");
    return problem;
  }

  @ExceptionHandler(IdempotencyKeyInUseException.class)
  ResponseEntity<ProblemDetail> keyInUse(IdempotencyKeyInUseException e) {
    ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    problem.setType(KEY_IN_USE);
    problem.setTitle("Idempotency key in use");
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .header(HttpHeaders.RETRY_AFTER, "1")
        .body(problem);
  }

  @ExceptionHandler({UnknownProductException.class, IdempotencyConflictException.class})
  ProblemDetail unprocessable(RuntimeException e) {
    return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, e.getMessage());
  }

  @ExceptionHandler(InventoryImportException.class)
  ProblemDetail badImport(InventoryImportException e) {
    return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
  }
}
