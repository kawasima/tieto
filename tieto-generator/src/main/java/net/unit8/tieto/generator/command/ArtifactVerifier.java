package net.unit8.tieto.generator.command;

import net.unit8.tieto.generator.ai.GeneratedFunction;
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
 * rather than to one run's AI output. {@code generate} runs them on the merged file before writing
 * it; {@code verify} runs them on the file as committed, after any hand edit, without regenerating.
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
        }
        if (!problems.isEmpty()) {
            throw new GeneratorException("The committed SQL does not pass the structural checks:\n  "
                    + String.join("\n  ", problems));
        }
    }

    /**
     * {@link #checkStatically}, then applies every block to the database and runs the signature,
     * read-smoke and injection checks for the current methods, inside a transaction that is always
     * rolled back.
     */
    static void verify(Connection conn, RepositorySpec repoSpec, SqlFunctionFile file) {
        checkStatically(repoSpec, file);
        List<GeneratedFunction> functions = new ArrayList<>();
        for (Map.Entry<String, String> block : file.blocks().entrySet()) {
            functions.add(new GeneratedFunction(block.getKey(), block.getValue(), null));
        }
        new DirectDeployer().verifyOnly(conn, functions,
                verificationsFor(repoSpec, repoSpec.methods()));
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
