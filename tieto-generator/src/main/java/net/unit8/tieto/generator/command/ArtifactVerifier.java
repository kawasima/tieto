package net.unit8.tieto.generator.command;

import net.unit8.tieto.generator.ai.GeneratedSqlValidator;
import net.unit8.tieto.generator.output.DirectDeployer;
import net.unit8.tieto.generator.output.ReadSmokeVerifier;
import net.unit8.tieto.generator.output.SignatureVerifier;
import net.unit8.tieto.generator.output.SpecInjectionProbe;
import net.unit8.tieto.generator.output.SqlFunctionFile;
import net.unit8.tieto.generator.parser.FunctionNaming;
import net.unit8.tieto.generator.parser.GeneratorException;
import net.unit8.tieto.generator.parser.MethodSpec;
import net.unit8.tieto.generator.parser.ParameterSpec;
import net.unit8.tieto.generator.parser.RepositorySpec;
import net.unit8.tieto.generator.parser.TypeDef;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The structural checks, applied to the committed SQL file as a whole — the artifact that ships —
 * rather than to one run's AI output. {@code generate} runs them on the exact text it is about to
 * write (or keeps); {@code verify} runs them on the file as it is on disk, after any hand edit.
 *
 * <p>Two properties make the result mean something about the release. The database check applies
 * that text as one script, in its own order, as a migration tool or {@code psql} would — not the
 * parsed blocks one by one. And it does not depend on what the target database already holds:
 * before applying the script, inside the same always-rolled-back transaction, it drops every
 * function the artifact is responsible for (its blocks, their helpers, the current methods' names,
 * and anything carrying this repository's ownership marker), so a function missing from the file
 * cannot be covered by an old copy in the database.</p>
 */
final class ArtifactVerifier {

    private ArtifactVerifier() {}

    /**
     * Checks the file without a database: every current method has its block, and every block passes
     * the same allowlist as AI output (only the expected {@code CREATE OR REPLACE FUNCTION}, its spec
     * helper and tieto's ownership comment; no {@code SECURITY DEFINER}; the Specification binding
     * contract).
     */
    static void checkStatically(RepositorySpec repoSpec, SqlFunctionFile file) {
        GeneratedSqlValidator validator = new GeneratedSqlValidator();
        List<String> problems = new ArrayList<>();
        Map<String, MethodSpec> current = currentMethods(repoSpec);
        for (String name : current.keySet()) {
            if (!file.has(name)) {
                problems.add("no block for " + name + " (the current version of "
                        + current.get(name).name() + ")");
            }
        }
        for (Map.Entry<String, String> block : file.blocks().entrySet()) {
            String name = block.getKey();
            MethodSpec method = current.get(name);
            // A superseded or orphaned block has no current method to say whether it is a
            // Specification function; its own helper declaration says so.
            boolean spec = method != null ? method.hasSpecParameter()
                    : block.getValue().toLowerCase(Locale.ROOT).contains(name + "_spec_to_sql");
            try {
                validator.validateCommitted(block.getValue(), name, spec);
            } catch (GeneratorException e) {
                problems.add(e.getMessage());
            }
            String helper = name + "_spec_to_sql";
            String lower = block.getValue().toLowerCase(Locale.ROOT);
            if (lower.contains(helper) && !declares(lower, helper)) {
                problems.add(name + " calls " + helper + ", which the file does not define; a database"
                        + " built from this file would not have it.");
            }
        }
        if (!problems.isEmpty()) {
            throw new GeneratorException("The committed SQL does not pass the structural checks:\n  "
                    + String.join("\n  ", problems));
        }
    }

    private static boolean declares(String lowerSql, String function) {
        return java.util.regex.Pattern.compile("function\\s+\"?" + java.util.regex.Pattern.quote(function) + "\"?\\s*\\(")
                .matcher(lowerSql).find();
    }

    /**
     * {@link #checkStatically} on {@code file}, then, inside a transaction that is always rolled back:
     * drops what the artifact must provide itself, applies {@code text} as one script, and runs the
     * signature, read-smoke and injection checks for the current methods.
     *
     * @param file the parsed form of {@code text}, for the static checks
     * @param text the exact SQL that is committed — what a migration tool would apply
     */
    static void verify(Connection conn, RepositorySpec repoSpec, SqlFunctionFile file, String text) {
        checkStatically(repoSpec, file);
        new DirectDeployer().verifyScript(conn,
                c -> dropProvidedFunctions(c, repoSpec, file),
                text,
                verificationsFor(repoSpec, repoSpec.methods()));
    }

    /**
     * Drops, within the verification transaction, every visible function the artifact is responsible
     * for, so applying the file is checked as on a database holding only the schema.
     */
    private static void dropProvidedFunctions(Connection conn, RepositorySpec repoSpec, SqlFunctionFile file) {
        java.util.Set<String> names = new java.util.TreeSet<>(file.blocks().keySet());
        names.addAll(currentMethods(repoSpec).keySet());
        for (String name : List.copyOf(names)) {
            names.add(name + "_spec_to_sql");
        }
        String sql = "SELECT p.oid::regprocedure::text FROM pg_proc p"
                + " WHERE pg_function_is_visible(p.oid) AND (p.proname = ANY(?)"
                + " OR obj_description(p.oid, 'pg_proc') LIKE ?)";
        List<String> signatures = new ArrayList<>();
        try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setArray(1, conn.createArrayOf("text", names.toArray()));
            ps.setString(2, net.unit8.tieto.generator.output.OwnershipMarker.PREFIX
                    + "%repository=" + repoSpec.simpleName() + " %");
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    signatures.add(rs.getString(1));
                }
            }
            try (java.sql.Statement stmt = conn.createStatement()) {
                for (String signature : signatures) {
                    stmt.execute("DROP FUNCTION " + signature);
                }
            }
        } catch (java.sql.SQLException e) {
            throw new GeneratorException("Could not set aside the existing functions before applying the"
                    + " file (" + e.getMessage() + "). Verify against a database holding only the schema.", e);
        }
    }

    private static Map<String, MethodSpec> currentMethods(RepositorySpec repoSpec) {
        Map<String, MethodSpec> current = new java.util.LinkedHashMap<>();
        for (MethodSpec method : repoSpec.methods()) {
            current.put(FunctionNaming.functionName(repoSpec, method), method);
        }
        return current;
    }

    /**
     * The deploy-time verifications for {@code methods}: a signature check for each, a read smoke for
     * each eligible read, and an injection probe per String leaf for each Specification method.
     */
    static List<DirectDeployer.DeployVerification> verificationsFor(
            RepositorySpec repoSpec, List<MethodSpec> methods) {
        SignatureVerifier signatureVerifier = new SignatureVerifier();
        ReadSmokeVerifier smokeVerifier = new ReadSmokeVerifier();
        SpecInjectionProbe probe = new SpecInjectionProbe();
        List<DirectDeployer.DeployVerification> verifications = new ArrayList<>();
        for (MethodSpec method : methods) {
            String functionName = FunctionNaming.functionName(repoSpec, method);
            SignatureVerifier.ExpectedSignature expected = SignatureVerifier.expectedFor(method);
            verifications.add(conn -> signatureVerifier.verify(conn, functionName, expected));
            if (method.hasSpecParameter()) {
                // Spec functions are verified behaviorally by the injection probe instead.
                List<String> probeSpecs = SpecInjectionProbe.probeSpecsFor(specTypeOf(method));
                if (probeSpecs.isEmpty()) {
                    System.out.println("  (no string-typed leaf to probe " + functionName
                            + "; relying on the static contract check)");
                }
                for (String probeSpec : probeSpecs) {
                    verifications.add(conn -> probe.verify(conn, functionName, probeSpec));
                }
            } else if (ReadSmokeVerifier.isEligible(method)) {
                verifications.add(conn -> smokeVerifier.verify(conn, functionName, method));
            } else if (ReadSmokeVerifier.isReadShaped(method)) {
                System.out.println("  (not read-smoking " + functionName
                        + "; a parameter is not a synthesizable simple type)");
            }
        }
        return verifications;
    }

    private static TypeDef specTypeOf(MethodSpec method) {
        return method.parameters().stream()
                .map(ParameterSpec::typeDef)
                .filter(t -> t != null && t.sealed())
                .findFirst()
                .orElseThrow();
    }
}
