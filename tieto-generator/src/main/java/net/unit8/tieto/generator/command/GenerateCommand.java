package net.unit8.tieto.generator.command;

import net.unit8.tieto.generator.ai.AiProvider;
import net.unit8.tieto.generator.ai.AiProviderFactory;
import net.unit8.tieto.generator.ai.GeneratedFunction;
import net.unit8.tieto.generator.ai.GeneratedSqlValidator;
import net.unit8.tieto.generator.ai.PromptBuilder;
import net.unit8.tieto.generator.parser.FunctionNaming;
import net.unit8.tieto.generator.parser.GeneratorException;
import net.unit8.tieto.generator.output.DirectDeployer;
import net.unit8.tieto.generator.output.OwnershipMarker;
import net.unit8.tieto.generator.output.SqlFunctionFile;
import net.unit8.tieto.generator.parser.MethodSpec;
import net.unit8.tieto.generator.parser.RepositoryParser;
import net.unit8.tieto.generator.parser.RepositorySpec;
import net.unit8.tieto.generator.schema.SchemaReader;
import net.unit8.tieto.generator.schema.TableInfo;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * CLI command that generates PostgreSQL functions from a Repository interface.
 */
@Command(name = "generate",
        description = "Generate PostgreSQL Functions from a Repository interface")
public class GenerateCommand implements Callable<Integer> {

    @Option(names = "--source-dir", required = true,
            description = "Root directory of Java sources")
    private Path sourceDir;

    @Option(names = "--repository", required = true,
            description = "Fully qualified Repository interface name")
    private String repositoryClassName;

    @Option(names = "--db-url", required = true,
            description = "JDBC URL for the target database")
    private String dbUrl;

    @Option(names = "--db-user", required = true,
            description = "Database username")
    private String dbUser;

    @Option(names = "--db-password", interactive = true, arity = "0..1",
            description = "Database password. Prefer the TIETO_DB_PASSWORD environment variable;"
                    + " pass the flag with no value to be prompted (no echo). Passing the value on"
                    + " the command line is insecure on shared hosts.")
    private String dbPassword;

    @Option(names = "--ai-provider",
            description = "AI provider: claude, openai, claude-cli")
    private String aiProvider;

    @Option(names = "--ai-api-key", interactive = true, arity = "0..1",
            description = "API key for the AI provider. Prefer the TIETO_AI_API_KEY environment"
                    + " variable; pass the flag with no value to be prompted (no echo).")
    private String aiApiKey;

    @Option(names = "--ai-model",
            description = "AI model override. Targets standard chat models (e.g. gpt-4o, "
                    + "claude-sonnet-4); OpenAI reasoning models (o1/o3) are not supported "
                    + "because they reject max_tokens and a non-default temperature.")
    private String aiModel;

    @Option(names = "--ai-command",
            description = "Custom CLI command for AI generation (e.g. \"ollama run codellama\")")
    private String aiCommand;

    @Option(names = "--ai-max-tokens", defaultValue = "8192",
            description = "Max output tokens for API providers (claude, openai). Raise this if a"
                    + " large function is rejected as truncated. Default: ${DEFAULT-VALUE}")
    private int aiMaxTokens;

    @Option(names = "--ai-request-timeout", defaultValue = "120",
            description = "Per-request timeout in seconds for HTTP AI providers (claude, openai)."
                    + " Default: ${DEFAULT-VALUE}")
    private int aiRequestTimeoutSeconds;

    @Option(names = "--ai-max-retries", defaultValue = "2",
            description = "Retries on transient (HTTP 429/5xx or network) failures for HTTP AI"
                    + " providers, with exponential backoff. Default: ${DEFAULT-VALUE}")
    private int aiMaxRetries;

    @Mixin
    private SqlArtifactOptions artifact = new SqlArtifactOptions();

    @Option(names = "--output-mode",
            description = "Output mode: 'file' (write SQL for review — the default) or 'deploy'"
                    + " (apply straight to the database, requires --yes). When omitted, --yes"
                    + " implies 'deploy' and its absence defaults to 'file'.")
    private String outputMode;   // null when unspecified; resolved by resolveOutputMode(...)

    @Option(names = {"--yes", "-y"},
            description = "Confirm deploying AI-generated SQL directly to the database. Required for"
                    + " --output-mode deploy, and (with no --output-mode) selects deploy. Prefer"
                    + " --output-mode file to review the SQL before applying it.")
    private boolean confirmDeploy;

    @Option(names = "--force",
            description = "Regenerate every current function version even if it already exists."
                    + " It only selects which functions are regenerated: every other block in the SQL"
                    + " file (e.g. a superseded _v1) is kept.")
    private boolean force;

    @Option(names = "--verify", negatable = true, defaultValue = "true",
            description = "In file mode, verify the whole SQL file as it will be committed — the"
                    + " functions generated now merged with those already in it, or the file as it is"
                    + " when nothing is generated — before writing: apply the file's exact text as"
                    + " one script, with the repository's existing functions set aside, and run the"
                    + " signature/read-smoke/injection checks, inside a transaction that is always"
                    + " rolled back; refuse to write (exit 2) if any fails."
                    + " On by default; --no-verify skips it. Needs a dev/CI database with CREATE"
                    + " FUNCTION rights; the database is left unchanged. Deploy mode always verifies."
                    + " To re-check the file after a hand edit, run `tieto verify`.")
    private boolean verify;

    /**
     * Resolves the effective output mode: an explicit {@code --output-mode} value is honoured as
     * given (including an invalid one, which the caller rejects); with none, {@code --yes} selects
     * {@code deploy} and its absence defaults to the safe {@code file}.
     */
    static String resolveOutputMode(String explicitMode, boolean confirmDeploy) {
        if (explicitMode != null) {
            return explicitMode;
        }
        return confirmDeploy ? "deploy" : "file";
    }

    @Override
    public Integer call() throws Exception {
        // The default is to write reviewable SQL to a file: generating straight into the live
        // database is the exception, not the norm. Resolve the mode so an explicit --output-mode
        // wins; otherwise --yes selects deploy (back-compat for existing scripts) and its absence
        // defaults to file.
        outputMode = resolveOutputMode(outputMode, confirmDeploy);

        // Reject an unknown --output-mode up front. Every downstream branch compares against
        // "deploy" and otherwise falls through to file output, so a typo like "Deploy" would
        // silently write a file instead of deploying — fail loudly.
        if (!"deploy".equals(outputMode) && !"file".equals(outputMode)) {
            System.err.println("Unknown --output-mode '" + outputMode
                    + "'. Use 'file' (default) or 'deploy'.");
            return 2;
        }

        // Deploy mode writes AI-generated SQL straight into the live database, so it
        // requires explicit confirmation. The safe posture is to write the SQL to a
        // file, review it, and apply it deliberately.
        if ("deploy".equals(outputMode) && !confirmDeploy) {
            System.err.println("Refusing to deploy AI-generated SQL directly to the database"
                    + " without confirmation. Re-run with --yes to deploy, or use --output-mode file"
                    + " to write the SQL for review before applying it.");
            return 2;
        }

        // Resolve secrets from the command line or, preferably, the environment, so
        // they need not appear in the process list or shell history. (An empty string
        // is a valid password, e.g. for trust/peer auth; only an absent one is an error.)
        dbPassword = SecretOption.resolve(dbPassword, System.getenv("TIETO_DB_PASSWORD"));
        if (dbPassword == null) {
            System.err.println("Database password is required: set the TIETO_DB_PASSWORD"
                    + " environment variable, or pass --db-password (you will be prompted).");
            return 2;
        }
        // The API key may legitimately come from a file via $(...); strip a stray newline.
        aiApiKey = SecretOption.resolve(aiApiKey, System.getenv("TIETO_AI_API_KEY"));
        if (aiApiKey != null) {
            aiApiKey = aiApiKey.strip();
        }

        if (urlEmbedsPassword(dbUrl)) {
            System.err.println("Warning: --db-url appears to embed a password; it is visible in the"
                    + " process list and shell history. Prefer --db-user with the TIETO_DB_PASSWORD"
                    + " environment variable (or --db-password to be prompted).");
        }

        System.out.println("Parsing repository: " + repositoryClassName);

        // 1. Parse Repository interface + Javadoc
        RepositorySpec repoSpec = new RepositoryParser().parse(sourceDir, repositoryClassName);
        System.out.println("Found " + repoSpec.methods().size() + " methods");

        // Fail before generating/deploying anything if two methods would map to
        // the same PostgreSQL function name (overloads at the same version).
        FunctionNaming.checkNoCollisions(repoSpec);

        // A test setup from an earlier version would keep passing against a stale copy of the
        // functions whatever is generated now, so it is migrated before anything runs.
        ModuleLayout layout = new ModuleLayout(sourceDir);
        java.util.Optional<String> stale = layout.staleFixtureProblem(repoSpec.simpleName());
        if (stale.isPresent()) {
            System.err.println(stale.get());
            return 2;
        }

        // File mode works on the module's committed SQL file — the one recorded in the pointer when
        // there is one — and reads it first: it decides what already exists, and a file the generator
        // cannot fully account for is refused now, before any AI call, never rewritten.
        Path sqlFile;
        SqlFunctionFile committed = null;
        if ("file".equals(outputMode)) {
            try {
                sqlFile = layout.resolveArtifact(repoSpec.simpleName(), artifact);
                committed = SqlFunctionFile.load(sqlFile, repoSpec.simpleName(), "");
            } catch (GeneratorException e) {
                System.err.println(e.getMessage());
                return 2;
            }
        } else {
            sqlFile = null;
            if (layout.recordedArtifact(repoSpec.simpleName()).isPresent()) {
                System.err.println("Warning: deploy mode changes only the database. The committed SQL"
                        + " file the Repository tests load, "
                        + layout.relative(layout.recordedArtifact(repoSpec.simpleName()).get())
                        + ", is not updated; generate in file mode to change what you commit.");
            }
        }

        // 2. Decide what to generate. Only this needs the existing functions; the schema and the AI
        //    are needed only when something is to be generated.
        List<MethodSpec> toGenerate = new ArrayList<>();
        for (MethodSpec method : repoSpec.methods()) {
            String versionedName = FunctionNaming.functionName(repoSpec, method);
            boolean exists = committed != null ? committed.has(versionedName)
                    : functionExistsInDb(versionedName);
            if (!force && exists) {
                System.out.println("Skipping " + versionedName + " (already exists)");
            } else {
                toGenerate.add(method);
            }
        }

        // 3. Generate each function via AI
        List<GeneratedFunction> functions = new ArrayList<>();
        AiProvider ai = null;
        if (!toGenerate.isEmpty()) {
            List<TableInfo> schema;
            try (Connection conn = DriverManager.getConnection(dbUrl, dbUser, dbPassword)) {
                schema = new SchemaReader().readSchema(conn);
            }
            System.out.println("Read " + schema.size() + " tables from database");
            ai = createAiProvider();
            PromptBuilder promptBuilder = new PromptBuilder();
            GeneratedSqlValidator validator = new GeneratedSqlValidator();
            for (MethodSpec method : toGenerate) {
                String versionedName = FunctionNaming.functionName(repoSpec, method);
                System.out.println("Generating function for: " + method.name() + " (v" + method.version() + ")...");
                GeneratedFunction generated = ai.generateFunction(promptBuilder.build(repoSpec, method, schema));
                // Never deploy or write unvalidated AI output: only the expected
                // CREATE OR REPLACE FUNCTION is allowed, plus the _spec_to_sql helper
                // when (and only when) the method takes a composable Specification.
                validator.validate(generated.sqlBody(), versionedName, hasSpecParameter(method));
                // Stamp tieto's ownership marker onto the validated SQL, so `functions prune` can later
                // tell this function apart from a hand-written one that happens to match the naming shape.
                functions.add(withOwnershipMarker(generated, repoSpec, method, versionedName));
                System.out.println("  -> " + generated.functionName());
            }
        }

        // 4. Output
        if ("deploy".equals(outputMode)) {
            if (functions.isEmpty()) {
                System.out.println("No functions to generate (all versions up to date)");
                return 0;
            }
            // Deploy and verify every function in one transaction: commit only if each
            // function's signature matches its method, each read smoke-runs without a SQL
            // error, and each spec probe proves leaf values are bound, not concatenated.
            List<DirectDeployer.DeployVerification> verifications =
                    ArtifactVerifier.verificationsFor(repoSpec, toGenerate);
            try (Connection conn = DriverManager.getConnection(dbUrl, dbUser, dbPassword)) {
                new DirectDeployer().deploy(conn, functions, verifications);
            }
            System.out.println("Deployed " + functions.size() + " functions to database");
            return 0;
        }

        // File mode. Whether anything was generated and whether the file is verified are separate
        // questions: --verify always checks the exact text that is (or stays) committed.
        if (!Files.exists(sqlFile) && !functions.isEmpty()) {
            committed = SqlFunctionFile.load(sqlFile, repoSpec.simpleName(), ai.provenance());
        }
        committed.putAll(functions);
        String text = functions.isEmpty() ? (Files.exists(sqlFile) ? Files.readString(sqlFile) : null)
                : committed.render();
        if (functions.isEmpty()) {
            System.out.println("No functions to generate (all versions up to date)");
        }
        if (verify && text != null) {
            try (Connection conn = DriverManager.getConnection(dbUrl, dbUser, dbPassword)) {
                ArtifactVerifier.verify(conn, repoSpec, committed, text);
            } catch (GeneratorException e) {
                System.err.println((functions.isEmpty() ? "Verification of " + sqlFile + " failed — "
                        : "Refusing to write SQL: verification failed — ") + e.getMessage()
                        + "\nFix the SQL (or the interface/schema and regenerate), or re-run with"
                        + " --no-verify to skip verification (not recommended for SQL you intend to"
                        + " commit).");
                return 2;
            }
            System.out.println("Verified " + sqlFile + " (" + committed.blocks().size()
                    + " function block(s)) against the database (rolled back; no changes made)");
        }
        if (!functions.isEmpty()) {
            committed.save(sqlFile);
            System.out.println("Wrote " + sqlFile);
        }
        return 0;
    }

    /**
     * Whether a JDBC URL embeds a password — either as a {@code password=} query parameter or
     * as {@code user:password@host} userinfo. Used only to warn; the username alone (no colon)
     * is not treated as a secret.
     */
    static boolean urlEmbedsPassword(String url) {
        if (url == null) {
            return false;
        }
        if (url.toLowerCase(Locale.ROOT).contains("password=")) {
            return true;
        }
        int schemeEnd = url.indexOf("://");
        if (schemeEnd < 0) {
            return false;
        }
        int authEnd = url.indexOf('/', schemeEnd + 3);
        String authority = authEnd < 0 ? url.substring(schemeEnd + 3) : url.substring(schemeEnd + 3, authEnd);
        int at = authority.indexOf('@');
        return at > 0 && authority.lastIndexOf(':', at) >= 0;
    }

    private static boolean hasSpecParameter(MethodSpec method) {
        return method.hasSpecParameter();
    }

    /** Appends tieto's ownership {@code COMMENT ON FUNCTION} marker to a validated function's SQL. */
    private static GeneratedFunction withOwnershipMarker(GeneratedFunction generated,
            RepositorySpec repoSpec, MethodSpec method, String functionName) {
        String body = generated.sqlBody().stripTrailing();
        if (!body.endsWith(";")) {
            // On its own line, so a trailing line comment in the body can't swallow the terminator.
            body += "\n;";
        }
        String marker = OwnershipMarker.forFunction(repoSpec.simpleName(), method.name(),
                method.version(), functionName, hasSpecParameter(method));
        return new GeneratedFunction(generated.functionName(), body + "\n\n" + marker, generated.testSql());
    }

    private boolean functionExistsInDb(String functionName) {
        try (Connection conn = DriverManager.getConnection(dbUrl, dbUser, dbPassword)) {
            return DeployedFunctions.existsInDatabase(conn, functionName);
        } catch (SQLException e) {
            throw new GeneratorException(
                    "Failed to connect to check whether function " + functionName
                            + " already exists: " + e.getMessage(), e);
        }
    }

    private AiProvider createAiProvider() {
        if (aiCommand != null) {
            return AiProviderFactory.createFromCommand(aiCommand);
        }
        if (aiProvider == null) {
            throw new GeneratorException(
                    "Either --ai-provider or --ai-command must be specified");
        }
        if (aiApiKey == null && !aiProvider.equalsIgnoreCase("claude-cli")) {
            throw new GeneratorException(
                    "--ai-api-key is required for provider: " + aiProvider);
        }
        if (aiMaxTokens < 1) {
            throw new GeneratorException("--ai-max-tokens must be at least 1, was " + aiMaxTokens);
        }
        if (aiRequestTimeoutSeconds < 1) {
            throw new GeneratorException(
                    "--ai-request-timeout must be at least 1, was " + aiRequestTimeoutSeconds);
        }
        if (aiMaxRetries < 0) {
            throw new GeneratorException("--ai-max-retries must not be negative, was " + aiMaxRetries);
        }
        return AiProviderFactory.create(
                aiProvider, aiApiKey, aiModel, aiMaxTokens, aiRequestTimeoutSeconds, aiMaxRetries);
    }
}
