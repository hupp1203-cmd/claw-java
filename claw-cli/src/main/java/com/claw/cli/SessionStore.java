package com.claw.cli;

import com.claw.core.ContextBuilder;
import com.claw.core.model.*;
import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.nio.file.*;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Atomic snapshots, with backwards-compatible loading for v1.1 sessions. */
final class SessionStore {
    static final Path DIRECTORY = Path.of(System.getProperty("user.home"), ".claw-java", "sessions");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm")
            .withZone(ZoneId.systemDefault());

    record SessionInfo(String id, String model, String time, int messageCount) {
        String shortId() { return id.substring(0, Math.min(8,id.length())); }
    }
    record Saved(String id, String provider, String model, String workspace, Conversation conversation) {}

    static void save(String id, String model, String provider, Path workspace, Conversation conversation) throws IOException {
        if (conversation.messageCount() == 0 && conversation.pins().isEmpty()
                && conversation.tasks().items().isEmpty() && !Files.exists(DIRECTORY.resolve(id + ".json"))) return;
        if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException("Invalid session ID");
        ContextBuilder.validate(conversation.getMessages());
        Files.createDirectories(DIRECTORY);
        var record = new LinkedHashMap<String,Object>();
        record.put("sessionId",id);
        record.put("model",model);
        record.put("provider",provider);
        record.put("savedAt",Instant.now().toString());
        record.put("systemPrompt",conversation.getSystemPrompt());
        record.put("pins",conversation.pins());
        record.put("workspace",workspace.toRealPath().toString());
        record.put("tasks",conversation.tasks().items());
        record.put("messages",conversation.getMessages());
        Path file = DIRECTORY.resolve(id + ".json");
        Path temp = Files.createTempFile(DIRECTORY,"save-", ".tmp");
        try {
            JSON.writeValue(temp.toFile(),record);
            try {
                Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static void save(ClawContext context) throws IOException {
        save(context.engine().getSessionId(),context.model(),context.config().provider(),
                context.config().workingDirectory(),context.engine().getConversation());
    }

    static List<Path> files(Path directory, String extension) throws IOException {
        if (!Files.isDirectory(directory)) return List.of();
        try (var entries = Files.list(directory)) {
            return entries.filter(p -> Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> p.getFileName().toString().matches("[0-9a-f-]{36}\\." + extension))
                    .sorted(Comparator.comparingLong(p -> -p.toFile().lastModified())).toList();
        }
    }

    static Path resolve(Path directory, String id, String extension) throws IOException {
        var files = files(directory,extension);
        if (id.equals("last") && !files.isEmpty()) return files.getFirst();
        if (!id.matches("[0-9a-f-]{1,36}")) throw new IllegalArgumentException("Invalid or missing ID");
        var matches = files.stream().filter(p -> p.getFileName().toString().startsWith(id)).limit(2).toList();
        if (matches.size() > 1) throw new IllegalArgumentException("Ambiguous ID. Use a longer prefix.");
        if (matches.isEmpty()) throw new IllegalArgumentException("No matching ID: " + id);
        return matches.getFirst();
    }

    static List<SessionInfo> list() throws IOException {
        var result = new ArrayList<SessionInfo>();
        for (Path file : files(DIRECTORY,"json")) {
            try {
                var data = JSON.readTree(file.toFile());
                String id = data.path("sessionId").asText();
                if (!file.getFileName().toString().equals(id + ".json")) continue;
                var time = TIME.format(Instant.parse(data.path("savedAt").asText()));
                result.add(new SessionInfo(id,data.path("model").asText("?"),time,data.path("messages").size()));
            } catch (IOException | RuntimeException ignored) {
                // A single corrupt snapshot must not hide the rest.
            }
        }
        return result;
    }

    static Saved load(String prefix) throws IOException {
        var file = resolve(DIRECTORY,prefix,"json");
        try {
            var data = JSON.readTree(file.toFile());
            String id = data.path("sessionId").asText();
            if (!file.getFileName().toString().equals(id + ".json") || !data.path("messages").isArray())
                throw new IllegalArgumentException();
            var conversation = new Conversation();
            for (var m : data.get("messages")) conversation.addMessage(JSON.treeToValue(m,Message.class));
            ContextBuilder.validate(conversation.getMessages());
            conversation.setSystemPrompt(data.path("systemPrompt").asText(null));
            for (var pin : data.path("pins")) conversation.pin(pin.asText());
            if (data.has("tasks"))
                conversation.tasks().replace(List.of(JSON.treeToValue(data.get("tasks"),TaskBoard.Item[].class)));
            return new Saved(id,data.path("provider").asText(),data.path("model").asText(),
                    data.path("workspace").asText(null),conversation);
        } catch (IOException | RuntimeException e) {
            throw new IOException("Invalid session: " + file.getFileName(),e);
        }
    }

    static void restore(ClawContext context, Saved saved) {
        if (!context.config().provider().equals(saved.provider()))
            throw new IllegalArgumentException("Session belongs to provider " + saved.provider()
                    + ". Restart with the matching --provider.");
        if (saved.workspace() != null && !context.config().workingDirectory().toAbsolutePath().normalize()
                .equals(Path.of(saved.workspace())))
            throw new IllegalArgumentException("Session workspace differs. Use -d " + saved.workspace());
        context.engine().resume(saved.id(),saved.conversation());
        context.history().clear();
        context.resetUsage();
    }
}
