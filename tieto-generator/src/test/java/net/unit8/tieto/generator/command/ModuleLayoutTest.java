package net.unit8.tieto.generator.command;

import net.unit8.tieto.generator.parser.GeneratorException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModuleLayoutTest {

    @TempDir
    Path module;

    @Test
    void theModuleRootIsTheDirectoryHoldingSrcMainJava() {
        ModuleLayout layout = new ModuleLayout(module.resolve("src/main/java"));
        assertThat(layout.knowsModuleRoot()).isTrue();
        assertThat(layout.relative(module.resolve("sql/order_repository.sql"))).isEqualTo("sql/order_repository.sql");
        assertThat(layout.testJavaDir()).isEqualTo(module.resolve("src/test/java"));
        assertThat(layout.pointer("OrderRepository")).isEqualTo(module.resolve(".tieto/order_repository.properties"));
    }

    @Test
    void withoutAPointerTheCommandLineOrTheDefaultDecides() {
        ModuleLayout layout = new ModuleLayout(module.resolve("src/main/java"));
        assertThat(layout.resolveArtifact("OrderRepository", options(null, null)))
                .isEqualTo(Path.of("sql/order_repository.sql"));
        assertThat(layout.resolveArtifact("OrderRepository", options(null, Path.of("db/x.sql"))))
                .isEqualTo(Path.of("db/x.sql"));
    }

    @Test
    void thePointerIsTheAnswerForEveryCommand() {
        ModuleLayout layout = new ModuleLayout(module.resolve("src/main/java"));
        layout.bindArtifact("OrderRepository", options(null, module.resolve("db/R__orders.sql")));
        Path recorded = module.resolve("db/R__orders.sql");

        assertThat(layout.resolveArtifact("OrderRepository", options(null, null)))
                .as("no option: the recorded file, not sql/").isEqualTo(recorded);
        assertThat(layout.resolveArtifact("OrderRepository", options(null, module.resolve("db/R__orders.sql"))))
                .as("naming the same file is fine").isEqualTo(recorded);
        assertThatThrownBy(() -> layout.resolveArtifact("OrderRepository",
                options(null, module.resolve("sql/order_repository.sql"))))
                .as("naming another file is refused, not an override")
                .isInstanceOf(GeneratorException.class)
                .hasMessageContaining("db/R__orders.sql")
                .hasMessageContaining("scaffold-test --output-file");
        assertThatThrownBy(() -> layout.resolveArtifact("OrderRepository",
                options(module.resolve("sql"), null)))
                .isInstanceOf(GeneratorException.class);
    }

    @Test
    void movingTheArtifactRefusesToLeaveTheFunctionsBehind() throws IOException {
        ModuleLayout layout = new ModuleLayout(module.resolve("src/main/java"));
        Path old = module.resolve("sql/order_repository.sql");
        Files.createDirectories(old.getParent());
        Files.writeString(old, "-- functions\n");
        layout.bindArtifact("OrderRepository", options(null, old));

        Path moved = module.resolve("db/R__orders.sql");
        assertThatThrownBy(() -> layout.bindArtifact("OrderRepository", options(null, moved)))
                .isInstanceOf(GeneratorException.class)
                .hasMessageContaining("git mv");

        // A target that already exists is no evidence it holds the old file's superseded versions.
        Files.createDirectories(moved.getParent());
        Files.writeString(moved, "-- only the current versions\n");
        assertThatThrownBy(() -> layout.bindArtifact("OrderRepository", options(null, moved)))
                .as("refused while the old file still exists, whatever the target holds")
                .isInstanceOf(GeneratorException.class)
                .hasMessageContaining("superseded");
        Files.delete(moved);
        assertThat(layout.resolveArtifact("OrderRepository", options(null, null)))
                .as("the record is unchanged after a refused move").isEqualTo(old);

        Files.createDirectories(moved.getParent());
        Files.move(old, moved);
        layout.bindArtifact("OrderRepository", options(null, moved));
        assertThat(layout.resolveArtifact("OrderRepository", options(null, null))).isEqualTo(moved);
    }

    private static SqlArtifactOptions options(Path dir, Path file) {
        SqlArtifactOptions o = new SqlArtifactOptions();
        o.outputDir = dir;
        o.outputFile = file;
        return o;
    }

    @Test
    void thePointerIsAReadablePropertiesFile() throws IOException {
        ModuleLayout layout = new ModuleLayout(module.resolve("src/main/java"));
        layout.bindArtifact("OrderRepository", options(null, module.resolve("db/a=b:c.sql")));
        java.util.Properties p = new java.util.Properties();
        try (var in = Files.newBufferedReader(layout.pointer("OrderRepository"))) {
            p.load(in);
        }
        assertThat(p.getProperty(ModuleLayout.POINTER_KEY)).isEqualTo("db/a=b:c.sql");
    }
}
