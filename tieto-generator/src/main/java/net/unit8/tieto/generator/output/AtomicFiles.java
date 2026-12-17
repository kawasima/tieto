package net.unit8.tieto.generator.output;

import net.unit8.tieto.generator.parser.GeneratorException;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Writes a file so that it is either entirely the old content or entirely the new: the content goes
 * to a temporary file in the same directory, which then replaces the target in one move. A process
 * stopped mid-write leaves at most a stray temporary file, never a truncated SQL file or pointer.
 */
public final class AtomicFiles {

    private AtomicFiles() {}

    public static void write(Path file, String content) {
        Path target = file.toAbsolutePath();
        Path dir = target.getParent();
        Path temp = null;
        try {
            Files.createDirectories(dir);
            temp = Files.createTempFile(dir, "." + target.getFileName(), ".tmp");
            Files.writeString(temp, content);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
        } catch (IOException e) {
            throw new GeneratorException("Failed to write " + file + ": " + e.getMessage(), e);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // best effort; the target is untouched either way
                }
            }
        }
    }
}
