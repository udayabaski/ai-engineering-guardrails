package example.orders.api;

import example.orders.service.IdempotencyConflictException;
import example.orders.service.IdempotencyKeyInUseException;
import example.orders.service.InsufficientStockException;
import example.orders.service.InventoryImportException;
import example.orders.service.OrderNotFoundException;
import example.orders.service.UnknownProductException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps domain exceptions to RFC 9457 problem details. */
@RestControllerAdvice
public class ApiExceptionHandler {
  @ExceptionHandler(OrderNotFoundException.class)
  ProblemDetail notFound(OrderNotFoundException e) {
    return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
  }

  @ExceptionHandler(InsufficientStockException.class)
  ProblemDetail insufficientStock(InsufficientStockException e) {
    return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
  }

  @ExceptionHandler(IdempotencyKeyInUseException.class)
  ProblemDetail keyInUse(IdempotencyKeyInUseException e) {
    return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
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
