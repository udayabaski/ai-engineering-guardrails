package example.orders.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import example.orders.IntegrationTest;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Guards against N+1 queries: a page of orders costs a fixed number of statements. */
class OrderQueryCountTest extends IntegrationTest {
  @Autowired EntityManagerFactory entityManagerFactory;

  @Test
  void aPageOfOrdersWithLinesTakesAtMostThreeStatements() throws Exception {
    String tenant = newTenant();
    for (int i = 0; i < 20; i++) {
      storedOrder(tenant, "alice", 3);
    }
    Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    statistics.clear();

    mvc.perform(get("/orders").param("size", "20").with(staff(tenant)))
        .andExpect(jsonPath("$.content.length()").value(20))
        .andExpect(jsonPath("$.content[0].lines.length()").value(3));

    // page of ids + count + one fetch of the orders with their lines
    assertThat(statistics.getPrepareStatementCount()).isLessThanOrEqualTo(3);
  }
}
