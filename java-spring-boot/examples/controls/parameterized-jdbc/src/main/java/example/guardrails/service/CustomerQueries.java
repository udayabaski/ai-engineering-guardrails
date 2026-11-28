package example.guardrails.service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;

/** Looks up orders for a customer. */
public final class CustomerQueries {
  private final DataSource dataSource;

  public CustomerQueries(DataSource dataSource) {
    this.dataSource = dataSource;
  }

  public List<Long> orderIds(String customer) throws SQLException {
    try (Connection connection = dataSource.getConnection();
        PreparedStatement statement = connection.prepareStatement("SELECT id FROM orders WHERE customer = ?")) {
      statement.setString(1, customer);
      try (ResultSet rows = statement.executeQuery()) {
        List<Long> ids = new ArrayList<>();
        while (rows.next()) {
          ids.add(rows.getLong("id"));
        }
        return ids;
      }
    }
  }
}
