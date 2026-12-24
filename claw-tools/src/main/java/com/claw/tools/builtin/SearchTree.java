package com.claw.tools.builtin;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;

/** Prune hidden subtrees before visiting their files. Never follow links. */
final class SearchTree {
    interface Visitor { boolean accept(Path file) throws IOException; }

    static void walk(Path root, String glob, Visitor visitor) throws IOException {
        if (!Files.exists(root)) throw new NoSuchFileException(root.toString());
        PathMatcher matcher = glob == null ? null : root.getFileSystem().getPathMatcher("glob:" + glob);
        PathMatcher atRoot = glob != null && glob.startsWith("**/")
                ? root.getFileSystem().getPathMatcher("glob:" + glob.substring(3)) : null;
        Files.walkFileTree(root, java.util.Set.of(), 20, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attr) {
                if (Thread.currentThread().isInterrupted()) return FileVisitResult.TERMINATE;
                return hidden(directory) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            private boolean hidden(Path path) {
                return !root.equals(path) && path.getFileName().toString().startsWith(".");
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attr) throws IOException {
                if (Thread.currentThread().isInterrupted()) return FileVisitResult.TERMINATE;
                if (!attr.isRegularFile() || hidden(file)) return FileVisitResult.CONTINUE;
                Path relative = root.equals(file) ? file.getFileName() : root.relativize(file);
                if (matcher == null || matcher.matches(file.getFileName()) || matcher.matches(relative)
                        || (atRoot != null && atRoot.matches(relative))) {
                    if (!visitor.accept(file)) return FileVisitResult.TERMINATE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                if (file.equals(root)) throw failure;
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
