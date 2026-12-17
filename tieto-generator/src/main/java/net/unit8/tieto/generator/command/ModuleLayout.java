package net.unit8.tieto.generator.command;

import net.unit8.tieto.generator.parser.FunctionNaming;
import net.unit8.tieto.generator.parser.GeneratorException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The module a repository lives in, derived from {@code --source-dir}: its root is the directory
 * holding {@code src/main/java} — the working directory Maven, Gradle and IDEs run tests in.
 *
 * <p>It also owns the <em>artifact pointer</em> {@code .tieto/<repository>.properties}: the one place
 * that records where the committed SQL file is. The scaffolded test reads the SQL file through it, so
 * the developer-owned test source never embeds a path that depends on {@code --output-dir},
 * {@code --output-file} or the file layout. The pointer belongs to the generator: {@code scaffold-test}
 * writes it and {@code generate} rewrites it on every file-mode run, so it always names the file
 * that was just generated. Its location is fixed relative to the module root on purpose — no option
 * can move it, so every command finds the same one.</p>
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

    /** Writes (or rewrites) the pointer so it names {@code sqlFile}. Returns whether it changed. */
    boolean writePointer(String repositorySimpleName, Path sqlFile) {
        Path pointer = pointer(repositorySimpleName);
        String content = "# Written by tieto-generator; do not edit. The Repository tests load the committed\n"
                + "# SQL file named here (relative to the module root). `tieto generate` keeps it current.\n"
                + POINTER_KEY + "=" + escapeProperty(relative(sqlFile)) + "\n";
        try {
            if (Files.exists(pointer) && Files.readString(pointer).equals(content)) {
                return false;
            }
            Files.createDirectories(pointer.toAbsolutePath().getParent());
            Files.writeString(pointer, content);
            return true;
        } catch (IOException e) {
            throw new GeneratorException("Failed to write " + pointer + ": " + e.getMessage(), e);
        }
    }

    /** Rewrites the pointer to name {@code sqlFile} if the module has one (i.e. it uses scaffolded tests). */
    void refreshPointer(String repositorySimpleName, Path sqlFile) {
        if (Files.exists(pointer(repositorySimpleName)) && writePointer(repositorySimpleName, sqlFile)) {
            System.out.println("Updated " + pointer(repositorySimpleName) + " to name " + relative(sqlFile));
        }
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
                + "\nThat test would keep passing against the stale copy. Migrate it first: delete the"
                + " copy, run `tieto scaffold-test` to create the pointer "
                + pointerRelative(repositorySimpleName) + " and a new test, move your assertions into"
                + " the new test, and delete the old one.");
    }

    private static boolean mentions(Path file, String text) {
        try {
            return Files.readString(file).contains(text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
