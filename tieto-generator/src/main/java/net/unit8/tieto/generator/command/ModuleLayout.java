package net.unit8.tieto.generator.command;

import net.unit8.tieto.generator.output.AtomicFiles;
import net.unit8.tieto.generator.parser.FunctionNaming;
import net.unit8.tieto.generator.parser.GeneratorException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.stream.Stream;

/**
 * The module a repository lives in, derived from {@code --source-dir}: its root is the directory
 * holding {@code src/main/java} — the working directory Maven, Gradle and IDEs run tests in.
 *
 * <p>It also owns the <em>artifact pointer</em> {@code .tieto/<repository>.properties}: the record of
 * which file is the repository's committed SQL. Once it exists it is the single answer for every
 * command — {@code generate} writes that file, {@code verify} checks it, the scaffolded test loads it
 * — so they cannot drift apart through a forgotten or mistyped option. Naming a different file on the
 * command line is an error, not an override. Only {@code scaffold-test} records or moves it, so moving
 * the artifact is always a deliberate step. Its location is fixed relative to the module root — no
 * option can move it — so every command finds the same one.</p>
 */
final class ModuleLayout {

    static final String POINTER_KEY = "functions.file";

    private final Path sourceDir;
    private final Path moduleRoot;       // relative or absolute; "" when unknown (current directory)
    private final int mainJavaIndex;

    ModuleLayout(Path sourceDir) {
        this.sourceDir = sourceDir.normalize();
        this.mainJavaIndex = mainJavaSegment(this.sourceDir);
        this.moduleRoot = rootOf(this.sourceDir, mainJavaIndex);
    }

    private static int mainJavaSegment(Path path) {
        int n = path.getNameCount();
        for (int i = 0; i + 3 <= n; i++) {
            if (path.getName(i).toString().equals("src")
                    && path.getName(i + 1).toString().equals("main")
                    && path.getName(i + 2).toString().equals("java")) {
                return i;
            }
        }
        return -1;
    }

    private static Path rootOf(Path src, int index) {
        if (index < 0) {
            return Path.of("");
        }
        Path root = src.getRoot();
        if (index == 0) {
            return root != null ? root : Path.of("");
        }
        Path prefix = src.subpath(0, index);
        return root != null ? root.resolve(prefix) : prefix;
    }

    /** Whether {@code --source-dir} contains {@code src/main/java}, i.e. the module root is known. */
    boolean knowsModuleRoot() {
        return mainJavaIndex >= 0;
    }

    Path moduleRoot() {
        return moduleRoot;
    }

    /** {@code src/test/java} (plus any sub-path {@code --source-dir} had below {@code src/main/java}). */
    Path testJavaDir() {
        if (mainJavaIndex < 0) {
            return sourceDir;
        }
        Path dir = moduleRoot.resolve("src").resolve("test").resolve("java");
        int n = sourceDir.getNameCount();
        if (mainJavaIndex + 3 < n) {
            dir = dir.resolve(sourceDir.subpath(mainJavaIndex + 3, n));
        }
        return dir;
    }

    /** {@code file} relative to the module root, with forward slashes so generated code is portable. */
    String relative(Path file) {
        Path root = moduleRoot.toAbsolutePath().normalize();
        return root.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    /** The pointer's path relative to the module root, as the scaffolded test refers to it. */
    static String pointerRelative(String repositorySimpleName) {
        return ".tieto/" + FunctionNaming.camelToSnake(repositorySimpleName) + ".properties";
    }

    Path pointer(String repositorySimpleName) {
        return moduleRoot.resolve(pointerRelative(repositorySimpleName));
    }

    /** The file the pointer records, resolved against the module root, or empty if there is no pointer. */
    Optional<Path> recordedArtifact(String repositorySimpleName) {
        Path pointer = pointer(repositorySimpleName);
        if (!Files.exists(pointer)) {
            return Optional.empty();
        }
        Properties properties = new Properties();
        try (var in = Files.newBufferedReader(pointer)) {
            properties.load(in);
        } catch (IOException e) {
            throw new GeneratorException("Failed to read " + pointer + ": " + e.getMessage(), e);
        }
        String file = properties.getProperty(POINTER_KEY);
        if (file == null || file.isBlank()) {
            throw new GeneratorException(pointer + " has no " + POINTER_KEY
                    + "; run `tieto scaffold-test` to record the SQL file again.");
        }
        return Optional.of(moduleRoot.resolve(file));
    }

    /**
     * The committed SQL file every command must use. With a pointer, the pointer decides: naming the
     * same file is accepted, naming another is refused, because the scaffolded test, {@code generate}
     * and {@code verify} would then be looking at different files. Without one, the file named on the
     * command line, else the default.
     */
    Path resolveArtifact(String repositorySimpleName, SqlArtifactOptions options) {
        Optional<Path> explicit = options.explicit(repositorySimpleName);
        Optional<Path> recorded = recordedArtifact(repositorySimpleName);
        if (recorded.isPresent()) {
            if (explicit.isPresent() && !same(explicit.get(), recorded.get())) {
                throw new GeneratorException(pointer(repositorySimpleName) + " records "
                        + relative(recorded.get()) + " as the committed SQL file, but this command names "
                        + relative(explicit.get()) + ". Drop the option to use the recorded file, or, to"
                        + " move the artifact, move the file and run `tieto scaffold-test --output-file "
                        + relative(explicit.get()) + "`.");
            }
            return recorded.get();
        }
        return explicit.orElseGet(() -> SqlArtifactOptions.defaultFile(repositorySimpleName));
    }

    /**
     * Records the committed SQL file for {@code scaffold-test}, the one command allowed to move it.
     * A move is accepted only once the old file is gone: while it exists, whatever the new location
     * holds, it may hold functions — a superseded version no current method refers to, which neither
     * {@code generate} nor {@code verify} would miss — that the new file lacks. Moving the file
     * itself ({@code git mv}) carries every block across.
     */
    Path bindArtifact(String repositorySimpleName, SqlArtifactOptions options) {
        Optional<Path> recorded = recordedArtifact(repositorySimpleName);
        Path target = options.explicit(repositorySimpleName)
                .orElseGet(() -> recorded.orElseGet(() -> SqlArtifactOptions.defaultFile(repositorySimpleName)));
        if (recorded.isPresent() && !same(recorded.get(), target) && Files.exists(recorded.get())) {
            Path old = recorded.get();
            throw new GeneratorException("The committed SQL file is " + relative(old) + ", and it still"
                    + " exists. Move the file itself (e.g. `git mv " + relative(old) + " "
                    + relative(target) + "`), then run this again. If " + relative(target) + " already"
                    + " exists, first copy into it every block of " + relative(old) + " it lacks, then"
                    + " delete " + relative(old) + ": superseded versions are in no current method, so"
                    + " no later check would notice them missing.");
        }
        if (writePointer(repositorySimpleName, target)) {
            System.out.println("Recorded " + relative(target) + " as the committed SQL file in "
                    + pointer(repositorySimpleName));
        }
        return target;
    }

    private static boolean same(Path a, Path b) {
        return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
    }

    /** Writes (or rewrites) the pointer so it names {@code sqlFile}. Returns whether it changed. */
    private boolean writePointer(String repositorySimpleName, Path sqlFile) {
        Path pointer = pointer(repositorySimpleName);
        String content = "# Written by `tieto scaffold-test`; do not edit. The committed SQL file of this\n"
                + "# repository (relative to the module root): generate writes it, verify checks it,\n"
                + "# and the Repository tests load it. Move it with `tieto scaffold-test --output-file`.\n"
                + POINTER_KEY + "=" + escapeProperty(relative(sqlFile)) + "\n";
        try {
            if (Files.exists(pointer) && Files.readString(pointer).equals(content)) {
                return false;
            }
        } catch (IOException e) {
            throw new GeneratorException("Failed to read " + pointer + ": " + e.getMessage(), e);
        }
        AtomicFiles.write(pointer, content);
        return true;
    }

    private static String escapeProperty(String value) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' || c == '=' || c == ':' || c == '#' || c == '!' || (c == ' ' && i == 0)) {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * Detects a test setup from before the pointer existed: earlier versions copied the functions to
     * {@code src/test/resources/tieto/<repository>_functions.sql} and generated tests that load that
     * copy. Such a test keeps passing against a stale copy while the committed SQL changes, so it must
     * be migrated before anything else runs. Returns the problem, or empty when there is none.
     */
    Optional<String> staleFixtureProblem(String repositorySimpleName) {
        String resource = "tieto/" + FunctionNaming.camelToSnake(repositorySimpleName) + "_functions.sql";
        List<String> found = new ArrayList<>();
        Path copy = moduleRoot.resolve("src/test/resources").resolve(resource);
        if (Files.exists(copy)) {
            found.add("the copy " + copy);
        }
        Path testRoot = moduleRoot.resolve("src/test/java");
        if (Files.isDirectory(testRoot)) {
            try (Stream<Path> files = Files.walk(testRoot)) {
                files.filter(f -> f.toString().endsWith(".java"))
                        .filter(f -> mentions(f, "\"" + resource + "\""))
                        .forEach(f -> found.add("the test " + f + ", which loads it"));
            } catch (IOException | UncheckedIOException e) {
                throw new GeneratorException("Failed to scan " + testRoot + ": " + e.getMessage(), e);
            }
        }
        if (found.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of("Found a test setup from an earlier tieto-generator that tests a copy of the"
                + " functions instead of the committed SQL file:\n  " + String.join("\n  ", found)
                + "\nThat test would keep passing against the stale copy. Migrate it in this order:"
                + " (1) move the old test out of src/test/java (keep it outside the module to copy"
                + " from); (2) delete the copy; (3) run `tieto scaffold-test`, which records the SQL"
                + " file in " + pointerRelative(repositorySimpleName) + " and writes a new test;"
                + " (4) port your assertions into the new test, then delete the old one. Check any"
                + " other test of your own that loads SQL for the same problem; this detects only"
                + " the default locations and resource name.");
    }

    private static boolean mentions(Path file, String text) {
        try {
            return Files.readString(file).contains(text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
