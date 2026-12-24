package com.claw.tools.builtin;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** A bounded session-local undo stack, never exposed to the model or serialized in chat history. */
public final class ChangeHistory {
    private static final int MAX_CHARS = 8 * 1024 * 1024;
    private static final int MAX_ENTRIES = 30;
    private final Deque<Change> changes = new ArrayDeque<>();
    private final Path root;
    private int chars;

    private record Change(Path path, String before, String after) {
        int size() { return (before == null ? 0 : before.length()) + after.length(); }
        String summary(Path root) {
            return (before == null ? "created " : "updated ") + root.relativize(path)
                    + "  " + (before == null ? 0 : before.length()) + " → " + after.length() + " chars";
        }
    }

    public ChangeHistory(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    synchronized void record(Path path, String before, String after) {
        if (Objects.equals(before,after)) return;
        var entry = new Change(path,before,after);
        changes.addFirst(entry);
        chars += entry.size();
        while (changes.size() > MAX_ENTRIES || chars > MAX_CHARS) chars -= changes.removeLast().size();
    }

    public synchronized void clear() {
        changes.clear();
        chars = 0;
    }

    public synchronized List<String> list() {
        return changes.stream().map(c -> c.summary(root)).toList();
    }

    /** Compact line preview, omitting unchanged prefix and suffix. */
    public synchronized String diff(int index) {
        if (index < 1 || index > changes.size()) throw new IllegalArgumentException("Use /changes for valid indexes");
        var entry = changes.stream().skip(index-1).findFirst().orElseThrow();
        String before = Objects.requireNonNullElse(entry.before(),"");
        var out = new StringBuilder(entry.summary(root)).append('\n');
        if (before.length() + entry.after().length() > 250_000)
            return out.append("Preview omitted for large change.").toString();
        var oldLines = before.split("\\n",-1);
        var newLines = entry.after().split("\\n",-1);
        int first = 0, a = oldLines.length, b = newLines.length;
        while (first < a && first < b && oldLines[first].equals(newLines[first])) first++;
        while (first < a && first < b && oldLines[a-1].equals(newLines[b-1])) { a--; b--; }
        out.append("@@ line ").append(first + 1).append(" @@\n");
        preview(out,"- ",oldLines,first,a);
        preview(out,"+ ",newLines,first,b);
        return out.toString();
    }

    private static void preview(StringBuilder out, String sign, String[] lines, int first, int end) {
        for (int i = first; i < Math.min(first+30,end); i++) {
            var line = lines[i];
            out.append(sign).append(line,0,Math.min(250,line.length()));
            if (line.length() > 250) out.append("…");
            out.append('\n');
        }
        if (end > first+30) out.append("... truncated\n");
    }

    public String undo() throws IOException, InterruptedException {
        Change latest;
        synchronized (this) {
            latest = changes.peekFirst();
            if (latest == null) return "No file changes to undo.";
        }
        Path path = latest.path();
        // Lock order matches the tools. Check against external edits before touching the file.
        synchronized (WorkspaceTool.lock(path)) {
            synchronized (this) {
                if (changes.peekFirst() != latest || !path.toRealPath().equals(path)
                        || !path.startsWith(root.toRealPath())
                        || !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)
                        || Files.size(path) > WorkspaceTool.MAX_FILE_BYTES
                        || !Files.readString(path).equals(latest.after()))
                    throw new IOException("File changed since this edit. Undo refused.");
                if (latest.before() == null) Files.delete(path);
                else WorkspaceTool.write(path,latest.before());
                changes.removeFirst();
                chars -= latest.size();
                return "Undone: " + latest.summary(root);
            }
        }
    }
}
