package example.orders.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import example.orders.IntegrationTest;
import org.junit.jupiter.api.Test;

/** Guards rollback on a checked exception: an import is all or nothing. */
class InventoryImportTest extends IntegrationTest {
  private org.springframework.test.web.servlet.ResultActions importCsv(String tenant, String csv)
      throws Exception {
    return mvc.perform(
        post("/admin/inventory")
            .with(staff(tenant))
            .with(csrf())
            .contentType("text/csv")
            .content(csv));
  }

  @Test
  void aMalformedLineImportsNothing() throws Exception {
    String tenant = newTenant();
    importCsv(tenant, "A,1.00,5\nB,not-a-price,3\n").andExpect(status().isBadRequest());

    assertThat(products.findByTenantIdAndSku(tenant, "A")).isEmpty();
  }

  @Test
  void importsAndRestocks() throws Exception {
    String tenant = newTenant();
    importCsv(tenant, "A,1.00,5\n\nB,2.00,3\n").andExpect(jsonPath("$.imported").value(2));
    importCsv(tenant, "A,1.50,9").andExpect(jsonPath("$.imported").value(1));

    assertThat(available(tenant, "A")).isEqualTo(9);
    assertThat(available(tenant, "B")).isEqualTo(3);
  }

  @Test
  void negativeOrIncompleteLinesAreRejected() throws Exception {
    String tenant = newTenant();
    importCsv(tenant, "A,1.00,-1").andExpect(status().isBadRequest());
    importCsv(tenant, "A,1.00").andExpect(status().isBadRequest());
    importCsv(tenant, ",1.00,1").andExpect(status().isBadRequest());
  }
}
