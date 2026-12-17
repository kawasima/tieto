package net.unit8.tieto.generator.command;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code tieto verify} checks the committed file as it is after review: a hand edit that breaks the
 * body or the allowlist fails it, and the database is left unchanged either way.
 */
@Testcontainers(disabledWithoutDocker = true)
class VerifyCommandIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @TempDir
    Path dir;

    private CommandFixture fx;
    private Path sqlFile;

    private static final String GOOD = """
            -- tieto:begin order_repository_find_by_id_v1
            CREATE OR REPLACE FUNCTION order_repository_find_by_id_v1(p_id BIGINT)
            RETURNS JSONB LANGUAGE plpgsql AS $$
            BEGIN
                RETURN (SELECT jsonb_build_object('id', o.id) FROM orders o WHERE o.id = p_id);
            END;
            $$;
            COMMENT ON FUNCTION order_repository_find_by_id_v1 IS 'tieto:generated repository=OrderRepository';
            -- tieto:end order_repository_find_by_id_v1
            """;

    @BeforeEach
    void setUp() throws IOException, SQLException {
        fx = new CommandFixture(dir);
        sqlFile = dir.resolve("sql/order_repository.sql");
        Files.createDirectories(sqlFile.getParent());
        try (Connection conn = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE IF NOT EXISTS orders (id BIGSERIAL PRIMARY KEY)");
        }
    }

    private int verify() {
        return fx.run(new VerifyCommand(), "--source-dir", fx.sourceDir.toString(),
                "--repository", "com.example.OrderRepository", "--output-file", sqlFile.toString(),
                "--db-url", POSTGRES.getJdbcUrl(), "--db-user", POSTGRES.getUsername(),
                "--db-password=" + POSTGRES.getPassword());
    }

    @Test
    void theCommittedFilePasses() throws IOException, SQLException {
        Files.writeString(sqlFile, GOOD);
        assertThat(verify()).isZero();
        assertThat(fx.out()).contains("Verified 1 function block(s)");
        try (Connection conn = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement stmt = conn.createStatement()) {
            assertThat(stmt.executeQuery("SELECT 1 FROM pg_proc WHERE proname = 'order_repository_find_by_id_v1'").next())
                    .as("verify rolls back; it deploys nothing").isFalse();
        }
    }

    @Test
    void aBodyBrokenByHandFails() throws IOException {
        Files.writeString(sqlFile, GOOD.replace("o.id = p_id", "o.order_no = p_id"));
        assertThat(verify()).isEqualTo(1);
        assertThat(fx.err()).contains("order_no");
    }

    @Test
    void securityDefinerAddedByHandFails() throws IOException {
        Files.writeString(sqlFile, GOOD.replace("LANGUAGE plpgsql", "LANGUAGE plpgsql SECURITY DEFINER"));
        assertThat(verify()).isEqualTo(1);
        assertThat(fx.err()).contains("SECURITY DEFINER");
    }

    @Test
    void aMissingCurrentFunctionFails() throws IOException {
        Files.writeString(sqlFile, GOOD.replace("find_by_id_v1", "find_by_id_v0"));
        assertThat(verify()).isEqualTo(1);
        assertThat(fx.err()).contains("no block for order_repository_find_by_id_v1");
    }
}
