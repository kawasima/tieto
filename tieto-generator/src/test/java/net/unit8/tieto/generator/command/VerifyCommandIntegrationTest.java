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
 * {@code tieto verify}, and {@code generate --verify}, check the committed file as it ships: the file
 * the module records, its exact text applied as one script in its own order, on a database where the
 * repository's existing functions cannot stand in for a missing one. The database is left unchanged.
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
        return verify("--output-file", sqlFile.toString());
    }

    private int verify(String... location) {
        java.util.List<String> args = new java.util.ArrayList<>(java.util.List.of(
                "--source-dir", fx.sourceDir.toString(), "--repository", "com.example.OrderRepository",
                "--db-url", POSTGRES.getJdbcUrl(), "--db-user", POSTGRES.getUsername(),
                "--db-password=" + POSTGRES.getPassword()));
        args.addAll(java.util.List.of(location));
        return fx.run(new VerifyCommand(), args.toArray(String[]::new));
    }

    private void sql(String statement) throws SQLException {
        try (Connection conn = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement stmt = conn.createStatement()) {
            stmt.execute(statement);
        }
    }

    /** A second block, sorting before find_by_id, that find_by_id calls. */
    private static final String HELPER_BLOCK = """
            -- tieto:begin order_repository_a_v1
            CREATE OR REPLACE FUNCTION order_repository_a_v1() RETURNS BIGINT LANGUAGE sql AS $$ SELECT 1::BIGINT $$;
            -- tieto:end order_repository_a_v1
            """;

    /** find_by_id as a LANGUAGE sql function calling order_repository_a_v1, checked when created. */
    private static final String CALLER_BLOCK = """
            -- tieto:begin order_repository_find_by_id_v1
            CREATE OR REPLACE FUNCTION order_repository_find_by_id_v1(p_id BIGINT)
            RETURNS JSONB LANGUAGE sql AS $$
                SELECT jsonb_build_object('id', o.id) FROM orders o WHERE o.id = p_id + order_repository_a_v1() - 1
            $$;
            -- tieto:end order_repository_find_by_id_v1
            """;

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

    @Test
    void aBlockMissingItsSemicolonFailsAlthoughEachStatementWouldRunAlone() throws IOException {
        // Run block by block this would pass; applied as one file, the COMMENT runs into the next
        // statement. Flyway and psql apply the file.
        Files.writeString(sqlFile, GOOD.replace("tieto:generated repository=OrderRepository';",
                "tieto:generated repository=OrderRepository'"));
        assertThat(verify()).isEqualTo(1);
        assertThat(fx.err()).contains("does not end with ';'");
    }

    @Test
    void theFileIsAppliedInItsOwnOrderNotSortedByName() throws IOException {
        // Sorted by name, the helper (a) would be created first and this would pass. In the file the
        // caller comes first, so applying the file fails, and so must verify.
        Files.writeString(sqlFile, CALLER_BLOCK + "\n" + HELPER_BLOCK);
        assertThat(verify()).isEqualTo(1);
        assertThat(fx.err()).contains("order_repository_a_v1");

        Files.writeString(sqlFile, HELPER_BLOCK + "\n" + CALLER_BLOCK);
        assertThat(verify()).as("the same blocks in a working order").isZero();
    }

    @Test
    void aFunctionMissingFromTheFileFailsOnADatabaseHoldingOnlyTheSchema() throws IOException {
        // Which state the file is checked against is the caller's choice; a schema-only database
        // (as in CI) is the one that shows the file builds an environment by itself.
        Files.writeString(sqlFile, CALLER_BLOCK);
        assertThat(verify()).isEqualTo(1);
        assertThat(fx.err()).contains("order_repository_a_v1");
    }

    @Test
    void renamingAParameterOfAnExistingFunctionFailsAsTheUpgradeWould() throws IOException, SQLException {
        // The released function names its parameter p_id; a regeneration calling it order_id is fine
        // on a fresh database, but CREATE OR REPLACE cannot apply it over the released one.
        sql("CREATE OR REPLACE FUNCTION order_repository_find_by_id_v1(p_id BIGINT) RETURNS JSONB"
                + " LANGUAGE sql AS $$ SELECT NULL::jsonb $$");
        try {
            Files.writeString(sqlFile, GOOD.replace("p_id", "order_id"));
            assertThat(verify()).isEqualTo(1);
            assertThat(fx.err()).contains("input parameter \"p_id\"");
            assertThat(existing("order_repository_find_by_id_v1"))
                    .as("the released function is left as it was").isTrue();
        } finally {
            sql("DROP FUNCTION order_repository_find_by_id_v1(BIGINT)");
        }
    }

    @Test
    void replacingAFunctionAViewDependsOnPasses() throws IOException, SQLException {
        // Same signature, new body: CREATE OR REPLACE applies over a dependent view, so must verify.
        sql("CREATE OR REPLACE FUNCTION order_repository_find_by_id_v1(p_id BIGINT) RETURNS JSONB"
                + " LANGUAGE sql AS $$ SELECT NULL::jsonb $$");
        sql("CREATE VIEW order_one AS SELECT order_repository_find_by_id_v1(1) AS o");
        try {
            Files.writeString(sqlFile, GOOD);
            assertThat(verify()).as(fx.err()).isZero();
        } finally {
            sql("DROP VIEW order_one");
            sql("DROP FUNCTION order_repository_find_by_id_v1(BIGINT)");
        }
    }

    private boolean existing(String function) throws SQLException {
        try (Connection conn = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement stmt = conn.createStatement()) {
            return stmt.executeQuery("SELECT 1 FROM pg_proc WHERE proname = '" + function + "'").next();
        }
    }

    @Test
    void withARecordedArtifactVerifyChecksThatFileAndRefusesAnother() throws IOException {
        Path recorded = dir.resolve("src/main/resources/db/R__orders.sql");
        Files.createDirectories(recorded.getParent());
        Files.writeString(recorded, GOOD.replace("LANGUAGE plpgsql", "LANGUAGE plpgsql SECURITY DEFINER"));
        Files.writeString(sqlFile, GOOD);
        assertThat(fx.run(new ScaffoldTestCommand(), "--source-dir", fx.sourceDir.toString(),
                "--repository", "com.example.OrderRepository", "--output-file", recorded.toString(),
                "--no-seed")).isZero();

        assertThat(verify()).as("naming the stale sql/ file is refused").isEqualTo(2);
        assertThat(fx.err()).contains("R__orders.sql");
        assertThat(verify(new String[0])).as("no option: the recorded file, which is bad").isEqualTo(1);
        assertThat(fx.err()).contains("R__orders.sql").contains("SECURITY DEFINER");
    }

    @Test
    void generateVerifiesTheCommittedFileEvenWhenNothingIsGenerated() throws IOException {
        // Every method already has its block, so nothing is generated and no AI is needed — but the
        // file was hand-edited, and --verify must still check it.
        Files.writeString(sqlFile, GOOD.replace("LANGUAGE plpgsql", "LANGUAGE plpgsql SECURITY DEFINER"));
        int code = fx.run(new GenerateCommand(), "--source-dir", fx.sourceDir.toString(),
                "--repository", "com.example.OrderRepository", "--output-file", sqlFile.toString(),
                "--db-url", POSTGRES.getJdbcUrl(), "--db-user", POSTGRES.getUsername(),
                "--db-password=" + POSTGRES.getPassword());
        assertThat(code).isEqualTo(2);
        assertThat(fx.out()).contains("No functions to generate");
        assertThat(fx.err()).contains("SECURITY DEFINER");
    }
}
