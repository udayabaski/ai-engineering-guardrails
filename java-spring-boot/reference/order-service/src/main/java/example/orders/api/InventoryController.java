package example.orders.api;

import example.orders.service.InventoryImportException;
import example.orders.service.InventoryImportService;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Staff-only stock import. */
@RestController
public class InventoryController {
  private final InventoryImportService imports;

  public InventoryController(InventoryImportService imports) {
    this.imports = imports;
  }

  @PostMapping(path = "/admin/inventory", consumes = "text/csv")
  public Map<String, Integer> importCsv(
      JwtAuthenticationToken token, @RequestBody @Size(max = 1_000_000) String csv)
      throws InventoryImportException {
    return Map.of("imported", imports.importCsv(CurrentUsers.from(token).tenantId(), csv));
  }
}
