package net.unit8.tieto.generator.command;

import com.github.javaparser.StaticJavaParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * The scaffolded test is the developer's acceptance gate: it must load the SQL file that is committed
 * — wherever that is, now or after it moves — and once it exists no command may overwrite it.
 */
class ScaffoldTestCommandTest {

    @TempDir
    Path dir;

    private CommandFixture fx;

    @BeforeEach
    void setUp() throws IOException {
        fx = new CommandFixture(dir);
    }

    private int scaffold(String... extra) {
        String[] base = {"--source-dir", fx.sourceDir.toString(), "--repository", "com.example.OrderRepository"};
        String[] args = new String[base.length + extra.length];
        System.arraycopy(base, 0, args, 0, base.length);
        System.arraycopy(extra, 0, args, base.length, extra.length);
        return fx.run(new ScaffoldTestCommand(), args);
    }

    @Test
    void needsNoDatabaseAndNoSqlFileYet() throws IOException {
        // Tests first: the scaffold can be written before anything is generated.
        assertThat(scaffold("--output-dir", dir.resolve("src/main/resources/db").toString())).isZero();
        assertThat(fx.testSource()).exists();
        assertThat(fx.out()).contains("does not exist yet");
        assertThatCode(() -> StaticJavaParser.parse(Files.readString(fx.testSource()))).doesNotThrowAnyException();
    }

    @Test
    void theTestReadsThePointerAndThePointerNamesTheCommittedFile() throws IOException {
        scaffold("--output-dir", dir.resolve("src/main/resources/db").toString());

        assertThat(Files.readString(fx.pointer()))
                .contains("functions.file=src/main/resources/db/order_repository.sql");
        assertThat(Files.readString(fx.testSource()))
                .contains(".tieto/order_repository.properties")
                .doesNotContain("order_repository.sql");
    }

    @Test
    void movingTheSqlFileUpdatesThePointerAndLeavesTheTestAlone() throws IOException {
        scaffold("--output-dir", dir.resolve("src/main/resources/db").toString());
        Files.writeString(fx.testSource(), "// my acceptance criteria, reading .tieto/order_repository.properties\n");

        // The project moves to a Flyway repeatable migration.
        Path migration = dir.resolve("src/main/resources/db/migration/R__order_repository_functions.sql");
        assertThat(scaffold("--output-file", migration.toString())).isZero();

        assertThat(Files.readString(fx.pointer()))
                .contains("functions.file=src/main/resources/db/migration/R__order_repository_functions.sql");
        assertThat(Files.readString(fx.testSource()))
                .isEqualTo("// my acceptance criteria, reading .tieto/order_repository.properties\n");
        assertThat(fx.out()).contains("untouched");
    }

    @Test
    void warnsWhenAnExistingTestDoesNotReadThePointer() throws IOException {
        Files.createDirectories(fx.testSource().getParent());
        Files.writeString(fx.testSource(), "// loads some SQL of its own\n");
        assertThat(scaffold()).isZero();
        assertThat(fx.err()).contains("does not read .tieto/order_repository.properties");
    }

    @Test
    void refusesWhileACopyFromAnEarlierVersionExists() throws IOException {
        fx.writeEarlierTestSetup(true, false);
        assertThat(scaffold()).isEqualTo(2);
        assertThat(fx.err()).contains("stale copy").contains("order_repository_functions.sql");
        assertThat(fx.testSource()).doesNotExist();
        assertThat(fx.pointer()).doesNotExist();
    }

    @Test
    void refusesWhileATestFromAnEarlierVersionLoadsTheCopy() throws IOException {
        // Even with the copy deleted, the old test must be migrated, not left to fail or pass by luck.
        fx.writeEarlierTestSetup(false, true);
        assertThat(scaffold()).isEqualTo(2);
        assertThat(fx.err()).contains("OrderRepositoryRoundTripTest.java, which loads it");
    }

    @Test
    void theMigrationTheRefusalDescribesCanBeFollowedAsWritten() throws IOException {
        fx.writeEarlierTestSetup(true, true);
        assertThat(scaffold()).isEqualTo(2);
        assertThat(fx.err()).contains("(1) move the old test out of src/test/java");

        // (1) move the old test out of src/test/java, keeping it to copy assertions from
        Path old = fx.module.resolve("src/test/java/com/example/OrderRepositoryRoundTripTest.java");
        Path kept = fx.module.resolve("migrating/OrderRepositoryRoundTripTest.java");
        Files.createDirectories(kept.getParent());
        Files.move(old, kept);
        // (2) delete the copy
        Files.delete(fx.module.resolve("src/test/resources/tieto/order_repository_functions.sql"));
        // (3) scaffold
        assertThat(scaffold()).isZero();
        assertThat(fx.testSource()).exists();
        assertThat(kept).as("the old assertions are still there to port").exists();
    }

    @Test
    void noSeedLeavesTheSeedOut() throws IOException {
        assertThat(scaffold("--no-seed")).isZero();
        assertThat(Files.readString(fx.testSource())).doesNotContain("SEED_RESOURCE");
    }

    @Test
    void noSeedAndSeedSqlTogetherAreRejected() {
        assertThat(scaffold("--no-seed", "--seed-sql", "db/seed.sql")).isEqualTo(2);
        assertThat(fx.err()).contains("--no-seed").contains("--seed-sql");
    }
}
