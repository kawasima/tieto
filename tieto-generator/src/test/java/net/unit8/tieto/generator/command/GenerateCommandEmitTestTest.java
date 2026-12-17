package net.unit8.tieto.generator.command;

import net.unit8.tieto.generator.parser.RepositoryParser;
import net.unit8.tieto.generator.parser.RepositorySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The emitted test is an acceptance gate: it must load the SQL file that is committed (never a copy),
 * and once it exists it belongs to the developer, so no flag may overwrite it.
 */
class GenerateCommandEmitTestTest {

    @TempDir
    Path module;

    private Path sourceDir;
    private RepositorySpec repoSpec;

    @BeforeEach
    void writeRepository() throws IOException {
        sourceDir = module.resolve("src/main/java");
        Path file = sourceDir.resolve("com/example/OrderRepository.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                package com.example;
                import java.util.Optional;
                public interface OrderRepository {
                    Optional<String> findById(Long id);
                }
                """);
        repoSpec = new RepositoryParser().parse(sourceDir, "com.example.OrderRepository");
    }

    private GenerateCommand command(String... extraArgs) {
        String[] base = {
                "--source-dir", sourceDir.toString(),
                "--repository", "com.example.OrderRepository",
                "--db-url", "jdbc:postgresql://localhost:5432/db",
                "--db-user", "tieto",
                "--emit-test",
        };
        String[] args = new String[base.length + extraArgs.length];
        System.arraycopy(base, 0, args, 0, base.length);
        System.arraycopy(extraArgs, 0, args, base.length, extraArgs.length);
        GenerateCommand command = new GenerateCommand();
        new CommandLine(command).parseArgs(args);
        return command;
    }

    private Path testSource() {
        return module.resolve("src/test/java/com/example/OrderRepositoryRoundTripTest.java");
    }

    @Test
    void fileModeTestLoadsTheCommittedSqlFileItself() throws IOException {
        Path committed = module.resolve("src/main/resources/db/order_repository.sql");
        Files.createDirectories(committed.getParent());
        Files.writeString(committed, "-- reviewed and hand-edited\n");

        command("--output-dir", module.resolve("src/main/resources/db").toString())
                .emitRoundTripTest(repoSpec);

        assertThat(Files.readString(testSource()))
                .contains("Path.of(\"src/main/resources/db/order_repository.sql\")");
        // No copy of the functions is made for the test to drift from.
        assertThat(module.resolve("src/test/resources")).doesNotExist();
        assertThat(Files.readString(committed)).isEqualTo("-- reviewed and hand-edited\n");
    }

    @Test
    void outputFileNamesTheCommittedArtifact() throws IOException {
        Path migration = module.resolve("src/main/resources/db/migration/R__order_repository_functions.sql");
        GenerateCommand command = command("--output-file", migration.toString());

        assertThat(command.sqlFile("OrderRepository")).isEqualTo(migration);
        command.emitRoundTripTest(repoSpec);
        assertThat(Files.readString(testSource()))
                .contains("Path.of(\"src/main/resources/db/migration/R__order_repository_functions.sql\")");
    }

    @Test
    void anExistingTestIsNeverOverwrittenEvenWithForce() throws IOException {
        Files.createDirectories(testSource().getParent());
        Files.writeString(testSource(), "// my acceptance criteria\n");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream original = System.out;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        try {
            command("--force").emitRoundTripTest(repoSpec);
        } finally {
            System.setOut(original);
        }

        assertThat(Files.readString(testSource())).isEqualTo("// my acceptance criteria\n");
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("untouched");
    }

    @Test
    void noSeedLeavesTheSeedOut() throws IOException {
        GenerateCommand command = command("--no-seed");
        assertThat(command.effectiveSeedSql()).isNull();
        command.emitRoundTripTest(repoSpec);
        assertThat(Files.readString(testSource())).doesNotContain("SEED_RESOURCE");
    }

    @Test
    void seedDefaultsToTheConventionalResource() {
        assertThat(command().effectiveSeedSql()).isEqualTo("db/02_testdata.sql");
        assertThat(command("--seed-sql", "fixtures/seed.sql").effectiveSeedSql())
                .isEqualTo("fixtures/seed.sql");
    }

    @Test
    void noSeedAndSeedSqlTogetherAreRejected() throws Exception {
        GenerateCommand command = command("--no-seed", "--seed-sql", "db/seed.sql");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream original = System.err;
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        try {
            assertThat(command.call()).isEqualTo(2);
        } finally {
            System.setErr(original);
        }
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("--no-seed").contains("--seed-sql");
    }
}
