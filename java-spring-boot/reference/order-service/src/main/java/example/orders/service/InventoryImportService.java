package example.orders.service;

import example.orders.persistence.ProductEntity;
import example.orders.persistence.ProductRepository;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Imports stock as CSV lines {@code sku,price,available}. All or nothing: Spring rolls back only on
 * unchecked exceptions by default, so the checked import exception is listed in rollbackFor.
 */
@Service
public class InventoryImportService {
  private final ProductRepository products;

  public InventoryImportService(ProductRepository products) {
    this.products = products;
  }

  @Transactional(rollbackFor = InventoryImportException.class)
  public int importCsv(String tenantId, String csv) throws InventoryImportException {
    List<String> lines = csv.lines().toList();
    // Stock rows are locked in SKU order, as when orders are placed and cancelled, so an import
    // and an order for the same products cannot deadlock. Each line is still validated and
    // written in turn; the transaction makes the import all or nothing.
    List<Integer> order =
        IntStream.range(0, lines.size())
            .filter(i -> !lines.get(i).isBlank())
            .boxed()
            .sorted(Comparator.comparing(i -> lines.get(i).split(",", -1)[0].trim()))
            .toList();
    for (int i : order) {
      upsert(tenantId, i + 1, lines.get(i));
    }
    return order.size();
  }

  private void upsert(String tenantId, int lineNo, String line) throws InventoryImportException {
    String[] fields = line.split(",", -1);
    if (fields.length != 3 || fields[0].isBlank()) {
      throw new InventoryImportException(lineNo);
    }
    String sku = fields[0].trim();
    BigDecimal price;
    int available;
    try {
      price = new BigDecimal(fields[1].trim());
      available = Integer.parseInt(fields[2].trim());
    } catch (NumberFormatException e) {
      throw new InventoryImportException(lineNo, e);
    }
    if (price.signum() < 0 || available < 0) {
      throw new InventoryImportException(lineNo);
    }
    products
        .findByTenantIdAndSku(tenantId, sku)
        .ifPresentOrElse(
            p -> p.restock(price, available),
            () ->
                products.save(
                    new ProductEntity(UUID.randomUUID(), tenantId, sku, price, available)));
  }
}
