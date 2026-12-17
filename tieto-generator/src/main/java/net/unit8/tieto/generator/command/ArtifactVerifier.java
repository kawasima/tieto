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
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The structural checks, applied to the committed SQL file as a whole — the artifact that ships —
 * rather than to one run's AI output. {@code generate} runs them on the exact text it is about to
 * write (or keeps); {@code verify} runs them on the file as it is on disk, after any hand edit.
 *
 * <p>The database check applies that text as one script, in its own order, as a migration tool or
 * {@code psql} would, to the database it is given, as that database is. It does not prepare the
 * database: which state the file is checked against is the caller's choice, and each answers a
 * different question. A database holding only the schema shows the file builds a fresh environment
 * by itself; a database holding the previous functions shows the file can be applied over them
 * ({@code CREATE OR REPLACE FUNCTION} cannot rename a parameter or change a return type). Run it
 * against both when both matter.</p>
 */
final class ArtifactVerifier {

    private ArtifactVerifier() {}

    /**
     * Checks the file without a database: every block belongs to this repository, every current
     * method has its block, every block passes the same allowlist as AI output (only the expected
     * {@code CREATE OR REPLACE FUNCTION}, its spec helper and tieto's ownership comment; no
     * {@code SECURITY DEFINER}; the Specification binding contract), and a body calls a
     * {@code _spec_to_sql} helper only if its block defines it.
     */
    static void checkStatically(RepositorySpec repoSpec, SqlFunctionFile file) {
        GeneratedSqlValidator validator = new GeneratedSqlValidator();
        List<String> problems = new ArrayList<>();
        Map<String, MethodSpec> current = currentMethods(repoSpec);
        String prefix = FunctionNaming.camelToSnake(repoSpec.simpleName()) + "_";
        Pattern shape = Pattern.compile("^" + Pattern.quote(prefix) + ".+_v\\d+$");
        for (String name : current.keySet()) {
            if (!file.has(name)) {
                problems.add("no block for " + name + " (the current version of "
                        + current.get(name).name() + ")");
            }
        }
        for (Map.Entry<String, String> block : file.blocks().entrySet()) {
            String name = block.getKey();
            if (!shape.matcher(name).matches()) {
                problems.add(name + " is not a function of " + repoSpec.simpleName() + " (its functions"
                        + " are named " + prefix + "<method>_v<N>); keep each repository's functions in"
                        + " its own file.");
                continue;
            }
            MethodSpec method = current.get(name);
            GeneratedSqlValidator.CommittedBlock parsed;
            try {
                // A superseded or removed version has no current method to say whether it is a
                // Specification function; the block's own declarations say so.
                parsed = method != null
                        ? validator.validateCommitted(block.getValue(), name, method.hasSpecParameter())
                        : validator.validateCommitted(block.getValue(), name);
            } catch (GeneratorException e) {
                problems.add(e.getMessage());
                continue;
            }
            for (String owner : parsed.markerRepositories()) {
                if (!owner.equals(repoSpec.simpleName())) {
                    problems.add(name + " carries the ownership marker of " + owner + ", not "
                            + repoSpec.simpleName() + "; keep each repository's functions in its own file.");
                }
            }
            String helper = name + "_spec_to_sql";
            if (parsed.calls(helper) && !parsed.declared().contains(helper)) {
                problems.add(name + " calls " + helper + ", which its block does not define; a database"
                        + " built from this file would not have it.");
            }
        }
        if (!problems.isEmpty()) {
            throw new GeneratorException("The committed SQL does not pass the structural checks:\n  "
                    + String.join("\n  ", problems));
        }
    }

    /**
     * {@link #checkStatically} on {@code file}, then, inside a transaction that is always rolled back:
     * applies {@code text} as one script to the database as it is, and runs the signature, read-smoke
     * and injection checks for the current methods.
     *
     * @param file the parsed form of {@code text}, for the static checks
     * @param text the exact SQL that is committed — what a migration tool would apply
     */
    static void verify(Connection conn, RepositorySpec repoSpec, SqlFunctionFile file, String text) {
        checkStatically(repoSpec, file);
        new DirectDeployer().verifyScript(conn, text, verificationsFor(repoSpec, repoSpec.methods()));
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
