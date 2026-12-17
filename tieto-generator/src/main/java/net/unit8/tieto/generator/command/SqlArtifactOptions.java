package net.unit8.tieto.generator.command;

import net.unit8.tieto.generator.parser.FunctionNaming;
import picocli.CommandLine.Option;

import java.nio.file.Path;

/**
 * Where a repository's committed SQL file lives. Shared by every command that touches it —
 * {@code generate}, {@code verify} and {@code scaffold-test} — so all of them name the same file.
 */
final class SqlArtifactOptions {

    @Option(names = "--output-dir", defaultValue = "sql/",
            description = "Directory of the committed SQL file, named <repository>.sql"
                    + " (e.g. order_repository.sql). Ignored when --output-file is given."
                    + " Default: ${DEFAULT-VALUE}")
    Path outputDir = Path.of("sql/");

    @Option(names = "--output-file",
            description = "The committed SQL file itself, when it is not <output-dir>/<repository>.sql"
                    + " (e.g. a Flyway repeatable migration src/main/resources/db/migration/"
                    + "R__order_repository_functions.sql).")
    Path outputFile;

    /**
     * The committed SQL file for a repository: {@code --output-file} when given, else
     * {@code <output-dir>/<repository>.sql}. It is the single identity of the generated SQL — the
     * skip check reads it, the writer merges into it, {@code verify} checks it, and the Repository
     * tests load it.
     */
    Path sqlFile(String repositorySimpleName) {
        if (outputFile != null) {
            return outputFile;
        }
        return outputDir.resolve(FunctionNaming.camelToSnake(repositorySimpleName) + ".sql");
    }
}
