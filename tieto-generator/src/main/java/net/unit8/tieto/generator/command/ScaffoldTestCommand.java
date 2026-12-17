package net.unit8.tieto.generator.command;

import net.unit8.tieto.generator.output.RepositoryTestGenerator;
import net.unit8.tieto.generator.parser.RepositoryParser;
import net.unit8.tieto.generator.parser.RepositorySpec;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * Scaffolds the acceptance test for a Repository — before any SQL exists, with no database and no
 * AI. It records the committed SQL file in {@code .tieto/<repository>.properties}, which every
 * command then uses, and the test loads the file through that record, so the test source never
 * embeds the file's location. Re-run it with {@code --output-file} to move the artifact.
 *
 * <p>The test source belongs to the developer once it exists: it is never overwritten.</p>
 */
@Command(name = "scaffold-test",
        description = "Scaffold the Repository's acceptance test (JUnit + Testcontainers) that loads the"
                + " committed SQL file. Needs no database and no AI; run it before `generate` to write"
                + " the tests first. An existing test is never overwritten.")
public final class ScaffoldTestCommand implements Callable<Integer> {

    static final String DEFAULT_SCHEMA_SQL = "db/01_schema.sql";
    static final String DEFAULT_SEED_SQL = "db/02_testdata.sql";

    @Option(names = "--source-dir", required = true,
            description = "Root directory of Java sources (its src/main/java locates the module root)")
    private Path sourceDir;

    @Option(names = "--repository", required = true,
            description = "Fully qualified Repository interface name")
    private String repositoryClassName;

    @Mixin
    private SqlArtifactOptions artifact = new SqlArtifactOptions();

    @Option(names = "--test-output-dir",
            description = "Directory for the test source. Default: the --source-dir with src/main/java"
                    + " replaced by src/test/java.")
    private Path testOutputDir;

    @Option(names = "--schema-sql", defaultValue = DEFAULT_SCHEMA_SQL,
            description = "Classpath resource holding the table DDL. Default: ${DEFAULT-VALUE}")
    private String schemaSql;

    @Option(names = "--seed-sql",
            description = "Classpath resource holding the seed data. Default: " + DEFAULT_SEED_SQL)
    private String seedSql;

    @Option(names = "--no-seed",
            description = "Load no seed data (no test needs rows that exist before it runs)."
                    + " Cannot be combined with --seed-sql.")
    private boolean noSeed;

    @Override
    public Integer call() {
        if (noSeed && seedSql != null) {
            System.err.println("--no-seed and --seed-sql contradict each other; pass one of them.");
            return 2;
        }
        RepositorySpec repoSpec = new RepositoryParser().parse(sourceDir, repositoryClassName);
        String repo = repoSpec.simpleName();
        ModuleLayout layout = new ModuleLayout(sourceDir);
        Optional<String> stale = layout.staleFixtureProblem(repo);
        if (stale.isPresent()) {
            System.err.println(stale.get());
            return 2;
        }
        if (!layout.knowsModuleRoot()) {
            System.err.println("Warning: --source-dir " + sourceDir + " has no src/main/java segment,"
                    + " so the module root is taken to be the current directory. The test resolves the"
                    + " pointer and the SQL file relative to the directory it runs in.");
        }

        Path sqlFile;
        try {
            sqlFile = layout.bindArtifact(repo, artifact);
        } catch (net.unit8.tieto.generator.parser.GeneratorException e) {
            System.err.println(e.getMessage());
            return 2;
        }
        if (!Files.exists(sqlFile)) {
            System.out.println(sqlFile + " does not exist yet: the test fails until `tieto generate`"
                    + " writes it.");
        }

        String packageName = packageOf(repoSpec.fullyQualifiedName());
        Path testDir = testOutputDir != null ? testOutputDir : layout.testJavaDir();
        Path testFile = testDir.resolve(packageName.replace('.', '/'))
                .resolve(RepositoryTestGenerator.className(repo) + ".java");
        try {
            if (Files.exists(testFile)) {
                System.out.println("Leaving " + testFile + " untouched (it already exists and is yours;"
                        + " delete it to re-scaffold)");
                if (!Files.readString(testFile).contains(ModuleLayout.pointerRelative(repo))) {
                    System.err.println("Warning: " + testFile + " does not read "
                            + ModuleLayout.pointerRelative(repo) + "; make sure it loads " + sqlFile
                            + ", the file you commit.");
                }
                return 0;
            }
            RepositoryTestGenerator.Options options = new RepositoryTestGenerator.Options(
                    packageName, repo, ModuleLayout.pointerRelative(repo), ModuleLayout.POINTER_KEY,
                    schemaSql, noSeed ? null : (seedSql != null ? seedSql : DEFAULT_SEED_SQL));
            String source = new RepositoryTestGenerator().generate(repoSpec.methods(), options);
            Files.createDirectories(testFile.toAbsolutePath().getParent());
            Files.writeString(testFile, source);
        } catch (java.io.IOException e) {
            System.err.println("Failed to write " + testFile + ": " + e.getMessage());
            return 1;
        }
        System.out.println("Wrote test scaffold " + testFile);
        return 0;
    }

    private static String packageOf(String fullyQualifiedName) {
        int lastDot = fullyQualifiedName.lastIndexOf('.');
        return lastDot < 0 ? "" : fullyQualifiedName.substring(0, lastDot);
    }
}
