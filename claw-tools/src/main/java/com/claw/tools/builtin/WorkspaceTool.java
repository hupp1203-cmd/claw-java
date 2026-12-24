package com.claw.tools.builtin;

import com.claw.tools.Tool;
import java.io.IOException;
import java.nio.file.*;
import java.util.Set;

/** File tools never follow symbolic links. Bash is a separate, privileged capability. */
public abstract class WorkspaceTool implements Tool {
    private final Path directory;
    static final int MAX_CHARS = 50_000;
    static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    private static final Set<String> PRIVATE = Set.of(".claw-java", ".git", ".ssh", ".aws", ".env");
    private static final Object[] LOCKS = new Object[64];

    static {
        java.util.Arrays.setAll(LOCKS, i -> new Object());
    }

    WorkspaceTool(Path directory) {
        this.directory = directory == null ? Tool.super.workingDirectory() : directory;
    }

    @Override public Path workingDirectory() { return directory; }

    protected Path resolve(String name) throws IOException {
        return resolve(workingDirectory(),name);
    }

    public static Path resolve(Path directory, String name) throws IOException {
        Path root = directory.toRealPath();
        Path path = root.resolve(name).normalize();
        if (!path.startsWith(root)) throw new SecurityException("Path outside workspace");
        Path current = root;
        for (Path part : root.relativize(path)) {
            current = current.resolve(part);
            if (PRIVATE.contains(part.toString()) || part.toString().startsWith(".env.")
                    || Files.isSymbolicLink(current)) {
                throw new SecurityException("Protected path or symbolic link: " + part);
            }
        }
        return path;
    }

    static Object lock(Path path) {
        return LOCKS[Math.floorMod(path.hashCode(), LOCKS.length)];
    }

    static void write(Path target, String text) throws IOException, InterruptedException {
        if (Files.exists(target) && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Not a regular file");
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(target.getParent(), ".claw-", ".tmp");
        try {
            Files.writeString(temp, text);
            if (Files.exists(target) && target.getFileSystem().supportedFileAttributeViews().contains("posix"))
                Files.setPosixFilePermissions(temp, Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS));
            if (Thread.interrupted()) throw new InterruptedException();
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
