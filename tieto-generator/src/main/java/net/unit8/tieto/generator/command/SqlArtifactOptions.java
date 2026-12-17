package net.unit8.tieto.generator.command;

import net.unit8.tieto.generator.parser.FunctionNaming;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.util.Optional;

/**
 * The location options for a repository's committed SQL file, shared by {@code generate},
 * {@code verify} and {@code scaffold-test}. They only say what the user asked for on this command
 * line; {@link ModuleLayout#resolveArtifact} decides the file, because once the module records its
 * artifact in {@code .tieto/<repository>.properties}, that record wins over any default.
 */
final class SqlArtifactOptions {

    static final Path DEFAULT_OUTPUT_DIR = Path.of("sql");

    @Option(names = "--output-dir",
            description = "Directory of the committed SQL file, named <repository>.sql"
                    + " (e.g. order_repository.sql). Default: sql/, or the file recorded in"
                    + " .tieto/<repository>.properties once `tieto scaffold-test` has recorded one.")
    Path outputDir;

    @Option(names = "--output-file",
            description = "The committed SQL file itself, when it is not <output-dir>/<repository>.sql"
                    + " (e.g. a Flyway repeatable migration src/main/resources/db/migration/"
                    + "R__order_repository_functions.sql).")
    Path outputFile;

    /** The file named on the command line, if any. */
    Optional<Path> explicit(String repositorySimpleName) {
        if (outputFile != null) {
            return Optional.of(outputFile);
        }
        if (outputDir != null) {
            return Optional.of(inDir(outputDir, repositorySimpleName));
        }
        return Optional.empty();
    }

    static Path defaultFile(String repositorySimpleName) {
        return inDir(DEFAULT_OUTPUT_DIR, repositorySimpleName);
    }

    private static Path inDir(Path dir, String repositorySimpleName) {
        return dir.resolve(FunctionNaming.camelToSnake(repositorySimpleName) + ".sql");
    }
}
