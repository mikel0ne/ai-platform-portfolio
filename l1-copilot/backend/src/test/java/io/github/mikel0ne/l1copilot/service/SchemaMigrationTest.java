package io.github.mikel0ne.l1copilot.service;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class SchemaMigrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    private DriverManagerDataSource database;
    private JdbcTemplate jdbc;

    @BeforeEach
    void emptyDatabase() {
        database = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = new JdbcTemplate(database);
        jdbc.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public");
    }

    @ParameterizedTest(name = "columns added by hand before: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("A database older than Flyway gets the new columns and keeps every row")
    void anOlderDatabaseKeepsItsData(boolean columnsAddedByHand) {
        run("db/migration/V1__baseline.sql", "data-postgresql.sql");
        if (columnsAddedByHand) {
            jdbc.execute("ALTER TABLE orders ADD COLUMN return_requested_at TIMESTAMP");
            jdbc.execute("ALTER TABLE tickets ADD COLUMN draft_key VARCHAR(36) UNIQUE");
            jdbc.update("UPDATE tickets SET draft_key = 'kept' WHERE id = 1");
        }
        List<Map<String, Object>> orders = rows("orders");
        List<Map<String, Object>> tickets = rows("tickets");

        migrate();

        assertThat(rows("orders")).isEqualTo(orders).hasSize(6);
        assertThat(rows("tickets")).isEqualTo(tickets).hasSize(3);
        assertThat(jdbc.queryForList("SELECT type FROM flyway_schema_history ORDER BY installed_rank", String.class))
                .containsExactly("BASELINE", "SQL");
        assertThat(uniqueKeysOn("draft_key")).isEqualTo(1);
        if (columnsAddedByHand) {
            assertThat(jdbc.queryForObject("SELECT draft_key FROM tickets WHERE id = 1", String.class)).isEqualTo("kept");
        }
    }

    @Test
    @DisplayName("Migrating twice changes nothing, and an empty database ends with the same unique key")
    void anEmptyDatabaseIsMigratedOnce() {
        assertThat(migrate()).isEqualTo(2);
        assertThat(migrate()).isZero();
        assertThat(uniqueKeysOn("draft_key")).isEqualTo(1);
    }

    private int migrate() {
        return Flyway.configure().dataSource(database).baselineOnMigrate(true).baselineVersion("1").load()
                .migrate().migrationsExecuted;
    }

    private void run(String... scripts) {
        var populator = new ResourceDatabasePopulator();
        populator.setSqlScriptEncoding("UTF-8");
        for (String script : scripts) {
            populator.addScript(new ClassPathResource(script));
        }
        populator.execute(database);
    }

    // The columns of the older schema, so both sides of the migration can be compared.
    private List<Map<String, Object>> rows(String table) {
        String columns = "orders".equals(table)
                ? "id, user_id, description, status, order_date, estimated_delivery, tracking_carrier, image_url"
                : "id, user_id, order_id, subject, description, status, created_at";
        return jdbc.queryForList("SELECT " + columns + " FROM " + table + " ORDER BY id");
    }

    private Integer uniqueKeysOn(String column) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM information_schema.constraint_column_usage u
                JOIN information_schema.table_constraints c USING (constraint_name)
                WHERE c.constraint_type = 'UNIQUE' AND u.column_name = ?""", Integer.class, column);
    }
}
