package dev.needsdatatransfer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Saves the original of every file before it is changed, so that a failed copy
 * can be rolled back and an operator can undo a copy by hand.
 */
final class BackupSession {

    private final Path serverRoot;
    private final Path folder;
    /** changed file -> backup of the original, or null if the file did not exist */
    private final Map<Path, Path> changes = new LinkedHashMap<>();
    private int externalCounter;

    BackupSession(Path serverRoot, Path folder) throws IOException {
        this.serverRoot = serverRoot.toAbsolutePath().normalize();
        this.folder = folder.toAbsolutePath().normalize();
        Files.createDirectories(this.folder);
    }

    Path folder() {
        return folder;
    }

    /** Must be called before a file is written or deleted. */
    void track(Path file) throws IOException {
        Path absolute = file.toAbsolutePath().normalize();
        if (changes.containsKey(absolute)) {
            return;
        }
        if (!Files.exists(absolute)) {
            changes.put(absolute, null);
            return;
        }
        Path relative = absolute.startsWith(serverRoot)
                ? serverRoot.relativize(absolute)
                : Path.of("external", (externalCounter++) + "_" + absolute.getFileName());
        Path backup = folder.resolve("files").resolve(relative);
        Files.createDirectories(backup.getParent());
        Files.copy(absolute, backup, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
        changes.put(absolute, backup);
    }

    void rollback(CopyReport report) {
        changes.forEach((file, backup) -> {
            try {
                if (backup == null) {
                    Files.deleteIfExists(file);
                } else {
                    Files.copy(backup, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                report.warn("Could not roll back " + file + ": " + e.getMessage());
            }
        });
    }

    String manifest() {
        StringBuilder out = new StringBuilder();
        changes.forEach((file, backup) -> out
                .append(backup == null ? "CREATED  " : "REPLACED ")
                .append(file)
                .append(System.lineSeparator()));
        return out.toString();
    }
}
