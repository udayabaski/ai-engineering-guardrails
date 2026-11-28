package example.orders.service;

import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Order counts per status. JdbcClient returns every connection to the pool. */
@Component
public class OrderReport {
  private final JdbcClient jdbc;

  public OrderReport(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public Map<String, Long> countByStatus(String tenantId) {
    return jdbc
        .sql("select status, count(*) as n from orders where tenant_id = :tenant group by status")
        .param("tenant", tenantId)
        .query((rs, row) -> Map.entry(rs.getString("status"), rs.getLong("n")))
        .list()
        .stream()
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
  }
}
