package example.orders.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import example.orders.IntegrationTest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Guards migration safety: every migration must apply to a database that already holds data, not
 * only to an empty one. Migrates a separate schema to V1, inserts an order, then migrates to the
 * latest version. Existing idempotency keys must keep working: they take the customer of the order
 * they produced.
 */
class MigrationSafetyTest extends IntegrationTest {
  private static final String SCHEMA = "migration_check";

  @Autowired PostgreSQLContainer postgres;

  private Flyway flyway(String target) {
    return Flyway.configure()
        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
        .schemas(SCHEMA)
        .locations("classpath:db/migration")
        .target(target)
        .load();
  }

  @Test
  void migrationsApplyToAPopulatedDatabase() throws SQLException {
    flyway("1").migrate();
    try (Connection connection =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Statement statement = connection.createStatement()) {
      statement.execute(
          "insert into "
              + SCHEMA
              + ".orders (id, tenant_id, customer_id, status, total, created_at, version)"
              + " values ('00000000-0000-0000-0000-000000000001', 't', 'c', 'PLACED', 1.00, now(), 0)");
      statement.execute(
          "insert into "
              + SCHEMA
              + ".idempotency_keys (id, tenant_id, idem_key, request_hash, order_id, created_at)"
              + " values (gen_random_uuid(), 't', 'k1', 'h', '00000000-0000-0000-0000-000000000001',"
              + " now())");

      flyway("latest").migrate();

      try (ResultSet rows = statement.executeQuery("select currency from " + SCHEMA + ".orders")) {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getString(1)).isEqualTo("EUR");
      }
      try (ResultSet rows =
          statement.executeQuery("select customer_id from " + SCHEMA + ".idempotency_keys")) {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getString(1)).isEqualTo("c");
      }
      try (ResultSet rows =
          statement.executeQuery(
              "select is_nullable from information_schema.columns where table_schema = '"
                  + SCHEMA
                  + "' and table_name = 'idempotency_keys' and column_name = 'customer_id'")) {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getString(1)).isEqualTo("NO");
      }
      try (ResultSet rows =
          statement.executeQuery(
              "select constraint_name from information_schema.table_constraints"
                  + " where table_schema = '"
                  + SCHEMA
                  + "' and table_name = 'idempotency_keys' and constraint_type = 'UNIQUE'")) {
        List<String> unique = new ArrayList<>();
        while (rows.next()) {
          unique.add(rows.getString(1));
        }
        // The key is unique per customer, no longer per tenant.
        assertThat(unique).containsExactly(IdempotencyKeyEntity.UNIQUE_KEY);
      }
    }
  }
}
