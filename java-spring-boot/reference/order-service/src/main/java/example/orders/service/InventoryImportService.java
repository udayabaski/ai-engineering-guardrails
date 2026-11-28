package example.orders.service;

import example.orders.persistence.ProductEntity;
import example.orders.persistence.ProductRepository;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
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
    int imported = 0;
    for (int i = 0; i < lines.size(); i++) {
      if (!lines.get(i).isBlank()) {
        upsert(tenantId, i + 1, lines.get(i));
        imported++;
      }
    }
    return imported;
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
