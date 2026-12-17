package net.unit8.tieto.generator.command;

import net.unit8.tieto.generator.output.SqlFunctionFile;
import net.unit8.tieto.generator.parser.FunctionNaming;
import net.unit8.tieto.generator.parser.GeneratorException;
import net.unit8.tieto.generator.parser.RepositoryParser;
import net.unit8.tieto.generator.parser.RepositorySpec;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.concurrent.Callable;

/**
 * Runs the structural checks on the committed SQL file as it is — after review and any hand edit —
 * without regenerating anything: the format, the allowlist (no {@code SECURITY DEFINER}, nothing but
 * the expected functions), a block for every current method, and the signature, read-smoke and
 * injection checks inside a transaction that is always rolled back.
 */
@Command(name = "verify",
        description = "Verify the committed SQL file against the Repository interface and a database,"
                + " without regenerating it. The file is applied to the database as it is, in a"
                + " transaction that is always rolled back: a database with only the schema checks a"
                + " fresh build, one with the previous functions checks an upgrade.")
public final class VerifyCommand implements Callable<Integer> {

    @Option(names = "--source-dir", required = true, description = "Root directory of Java sources")
    private Path sourceDir;

    @Option(names = "--repository", required = true,
            description = "Fully qualified Repository interface name")
    private String repositoryClassName;

    @Mixin
    private SqlArtifactOptions artifact = new SqlArtifactOptions();

    @Option(names = "--db-url", required = true,
            description = "JDBC URL of a dev/CI database holding the schema (needs CREATE FUNCTION)")
    private String dbUrl;

    @Option(names = "--db-user", required = true, description = "Database username")
    private String dbUser;

    @Option(names = "--db-password", interactive = true, arity = "0..1",
            description = "Database password. Prefer the TIETO_DB_PASSWORD environment variable;"
                    + " pass the flag with no value to be prompted (no echo).")
    private String dbPassword;

    @Override
    public Integer call() throws Exception {
        dbPassword = SecretOption.resolve(dbPassword, System.getenv("TIETO_DB_PASSWORD"));
        if (dbPassword == null) {
            System.err.println("Database password is required: set the TIETO_DB_PASSWORD"
                    + " environment variable, or pass --db-password (you will be prompted).");
            return 2;
        }
        RepositorySpec repoSpec = new RepositoryParser().parse(sourceDir, repositoryClassName);
        FunctionNaming.checkNoCollisions(repoSpec);
        ModuleLayout layout = new ModuleLayout(sourceDir);
        Path sqlFile;
        try {
            sqlFile = layout.resolveArtifact(repoSpec.simpleName(), artifact);
        } catch (GeneratorException e) {
            System.err.println(e.getMessage());
            return 2;
        }
        if (!Files.exists(sqlFile)) {
            System.err.println(sqlFile + " does not exist; nothing to verify.");
            return 2;
        }
        try {
            // The text on disk is what ships: parse it for the static checks, apply it unchanged.
            String text = Files.readString(sqlFile);
            SqlFunctionFile file = SqlFunctionFile.parse(text, sqlFile.toString());
            try (Connection conn = DriverManager.getConnection(dbUrl, dbUser, dbPassword)) {
                ArtifactVerifier.verify(conn, repoSpec, file, text);
            }
            System.out.println("Verified " + file.blocks().size() + " function block(s) of " + sqlFile
                    + " (rolled back)");
            return 0;
        } catch (GeneratorException e) {
            System.err.println("Verification of " + sqlFile + " failed: " + e.getMessage());
            return 1;
        }
    }
}
