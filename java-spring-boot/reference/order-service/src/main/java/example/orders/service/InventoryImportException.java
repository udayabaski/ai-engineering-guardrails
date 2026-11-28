package example.orders.service;

/** A malformed import line. Checked: callers must decide what a failed import means. */
public class InventoryImportException extends Exception {
  private static final long serialVersionUID = 1L;

  public InventoryImportException(int line, Throwable cause) {
    super("invalid inventory line " + line, cause);
  }

  public InventoryImportException(int line) {
    super("invalid inventory line " + line);
  }
}
