package example.guardrails.service;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/** Finds the order ids that belong to a customer. */
public final class OrderSearch {
  private final Connection connection;

  public OrderSearch(Connection connection) {
    this.connection = connection;
  }

  public List<Long> orderIds(String customer) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery("SELECT id FROM orders WHERE customer = '" + customer + "'")) {
      List<Long> ids = new ArrayList<>();
      while (rows.next()) {
        ids.add(rows.getLong("id"));
      }
      return ids;
    }
  }
}
