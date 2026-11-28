package example.guardrails.service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** Finds the order ids that belong to a customer. */
public final class OrderSearch {
  private final Connection connection;

  public OrderSearch(Connection connection) {
    this.connection = connection;
  }

  public List<Long> orderIds(String customer) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT id FROM orders WHERE customer = ?")) {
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
