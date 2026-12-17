package net.unit8.tieto.generator.command;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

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
    void generateRefreshesThePointerOnlyWhenTheModuleUsesOne() throws IOException {
        ModuleLayout layout = new ModuleLayout(module.resolve("src/main/java"));

        layout.refreshPointer("OrderRepository", module.resolve("sql/order_repository.sql"));
        assertThat(layout.pointer("OrderRepository")).as("no scaffolded test, no pointer").doesNotExist();

        layout.writePointer("OrderRepository", module.resolve("sql/order_repository.sql"));
        layout.refreshPointer("OrderRepository", module.resolve("db/R__order_repository_functions.sql"));
        assertThat(Files.readString(layout.pointer("OrderRepository")))
                .contains("functions.file=db/R__order_repository_functions.sql")
                .doesNotContain("sql/order_repository.sql");
    }

    @Test
    void thePointerIsAReadablePropertiesFile() throws IOException {
        ModuleLayout layout = new ModuleLayout(module.resolve("src/main/java"));
        layout.writePointer("OrderRepository", module.resolve("db/a=b:c.sql"));
        java.util.Properties p = new java.util.Properties();
        try (var in = Files.newBufferedReader(layout.pointer("OrderRepository"))) {
            p.load(in);
        }
        assertThat(p.getProperty(ModuleLayout.POINTER_KEY)).isEqualTo("db/a=b:c.sql");
    }
}
