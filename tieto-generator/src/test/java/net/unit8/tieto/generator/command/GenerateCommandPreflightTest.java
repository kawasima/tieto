package net.unit8.tieto.generator.command;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What {@code generate} refuses before it reads the schema or calls the AI: a committed SQL file it
 * cannot fully account for, and a test setup that would test a stale copy. (The DB URL points nowhere,
 * so reaching the database would fail differently.)
 */
class GenerateCommandPreflightTest {

    @TempDir
    Path dir;

    private CommandFixture fx;
    private Path sqlFile;

    @BeforeEach
    void setUp() throws IOException {
        fx = new CommandFixture(dir);
        sqlFile = dir.resolve("src/main/resources/db/order_repository.sql");
        Files.createDirectories(sqlFile.getParent());
    }

    private int generate(String... extra) {
        String[] base = {"--source-dir", fx.sourceDir.toString(), "--repository", "com.example.OrderRepository",
                "--db-url", "jdbc:postgresql://127.0.0.1:1/none", "--db-user", "u", "--db-password=x",
                "--ai-provider", "claude-cli", "--output-dir", sqlFile.getParent().toString()};
        String[] args = new String[base.length + extra.length];
        System.arraycopy(base, 0, args, 0, base.length);
        System.arraycopy(extra, 0, args, base.length, extra.length);
        return fx.run(new GenerateCommand(), args);
    }

    @Test
    void aFileWithoutMarkersIsRefusedUnchangedEvenWithForce() throws IOException {
        String legacy = "CREATE OR REPLACE FUNCTION order_repository_find_by_id_v1() RETURNS int LANGUAGE sql AS $$ SELECT 1 $$;\n"
                + "CREATE OR REPLACE FUNCTION order_repository_find_by_id_v2() RETURNS int LANGUAGE sql AS $$ SELECT 2 $$;\n";
        Files.writeString(sqlFile, legacy);

        assertThat(generate("--force")).isEqualTo(2);
        assertThat(fx.err()).contains("left unchanged").contains("SQL before the first tieto block");
        assertThat(Files.readString(sqlFile)).isEqualTo(legacy);
    }

    @Test
    void contentOutsideTheBlocksIsRefusedUnchanged() throws IOException {
        String content = "-- tieto:begin order_repository_find_by_id_v1\n"
                + "CREATE OR REPLACE FUNCTION order_repository_find_by_id_v1(p bigint) RETURNS jsonb LANGUAGE sql AS $$ SELECT NULL::jsonb $$;\n"
                + "-- tieto:end order_repository_find_by_id_v1\n\n"
                + "GRANT EXECUTE ON FUNCTION order_repository_find_by_id_v1(bigint) TO app;\n";
        Files.writeString(sqlFile, content);

        assertThat(generate("--force")).isEqualTo(2);
        assertThat(fx.err()).contains("content outside any tieto block: GRANT EXECUTE");
        assertThat(Files.readString(sqlFile)).isEqualTo(content);
    }

    @Test
    void anEarlierTestSetupIsRefusedInEitherMode() throws IOException {
        fx.writeEarlierTestSetup(true, true);
        assertThat(generate()).isEqualTo(2);
        assertThat(fx.err()).contains("stale copy");

        CommandFixture deploy = new CommandFixture(dir);
        assertThat(deploy.run(new GenerateCommand(), "--source-dir", fx.sourceDir.toString(),
                "--repository", "com.example.OrderRepository", "--db-url", "jdbc:postgresql://127.0.0.1:1/none",
                "--db-user", "u", "--db-password=x", "--ai-provider", "claude-cli", "--yes")).isEqualTo(2);
        assertThat(deploy.err()).contains("stale copy");
    }
}
