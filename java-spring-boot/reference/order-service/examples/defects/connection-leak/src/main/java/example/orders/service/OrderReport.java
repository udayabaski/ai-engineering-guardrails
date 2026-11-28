package example.orders.service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/** Order counts per status. */
@Component
public class OrderReport {
  private final DataSource dataSource;

  public OrderReport(DataSource dataSource) {
    this.dataSource = dataSource;
  }

  public Map<String, Long> countByStatus(String tenantId) {
    try {
      Connection connection = dataSource.getConnection();
      PreparedStatement statement =
          connection.prepareStatement(
              "select status, count(*) as n from orders where tenant_id = ? group by status");
      statement.setString(1, tenantId);
      ResultSet rows = statement.executeQuery();
      Map<String, Long> counts = new HashMap<>();
      while (rows.next()) {
        counts.put(rows.getString("status"), rows.getLong("n"));
      }
      return counts;
    } catch (SQLException e) {
      throw new IllegalStateException("order report failed", e);
    }
  }
}
