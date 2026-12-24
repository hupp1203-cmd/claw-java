package com.claw.provider;

import com.claw.core.ProviderFailure;
import com.claw.core.model.ToolCall;
import com.fasterxml.jackson.databind.JsonNode;
import okio.BufferedSource;
import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;

import static com.claw.provider.ProviderResponse.*;

/** Per-request SSE state. Never infer executable arguments from a broken or truncated stream. */
final class StreamDecoder {
    private static final int LIMIT = 16 * 1024 * 1024;
    private final StringBuilder text = new StringBuilder();
    private final TreeMap<Integer, Part> parts = new TreeMap<>();
    private final Consumer<String> tokens;
    private boolean truncated;
    private boolean finished;
    private Usage usage;

    private static final class Part {
        String id = "";
        String name = "";
        JsonNode initial;
        boolean closed;
        final StringBuilder args = new StringBuilder();
    }

    StreamDecoder(Consumer<String> tokens) { this.tokens = tokens; }

    ProviderResponse read(BufferedSource source) throws IOException {
        var data = new StringBuilder();
        String type = "";
        int total = 0;
        while (!source.exhausted()) {
            String line = source.readUtf8LineStrict(LIMIT);
            total += line.length() + 1;
            if (total > LIMIT) throw malformed();
            if (line.startsWith("event:")) type = line.substring(6).trim();
            if (line.startsWith("data:")) data.append(line.substring(5).stripLeading()).append('\n');
            if (!line.isEmpty()) continue;
            if (!data.isEmpty()) {
                if (accept(type, data.toString().strip())) return finish();
                data.setLength(0);
            }
            type = "";
        }
        if (!data.isEmpty() && accept(type,data.toString().strip())) return finish();
        if (finished) return finish();
        throw malformed();
    }

    private void token(String delta) {
        if (delta.isEmpty()) return;
        text.append(delta);
        if (tokens != null) tokens.accept(delta);
    }

    private boolean accept(String type, String raw) throws ProviderFailure {
        if ("[DONE]".equals(raw)) return true;
        if (raw.isEmpty()) return false;
        JsonNode event = json(raw);
        if (!event.isObject() || event.has("error") || type.equals("error")) throw malformed();
        usage = Usage.update(usage,event.path("message").path("usage"));
        usage = Usage.update(usage,event.path("usage"));
        if (event.has("choices")) {
            var choice = event.path("choices").path(0);
            var delta = choice.path("delta");
            token(delta.path("content").asText(""));
            for (var call : delta.path("tool_calls")) {
                int index = call.path("index").asInt(-1);
                if (index < 0) throw malformed();
                Part part = parts.computeIfAbsent(index, i -> new Part());
                if (call.hasNonNull("id")) part.id = call.get("id").asText();
                var fn = call.path("function");
                if (fn.hasNonNull("name")) part.name = fn.get("name").asText();
                part.args.append(fn.path("arguments").asText(""));
            }
            if (choice.hasNonNull("finish_reason")) {
                finished = true;
                truncated = "length".equals(choice.get("finish_reason").asText());
            }
            return false;
        }
        int index = event.path("index").asInt(-1);
        var delta = event.path("delta");
        switch (event.path("type").asText(type)) {
            case "content_block_start" -> {
                var block = event.path("content_block");
                if ("tool_use".equals(block.path("type").asText())) {
                    Part part = new Part();
                    part.id = block.path("id").asText("");
                    part.name = block.path("name").asText("");
                    part.initial = block.path("input");
                    if (index < 0 || parts.putIfAbsent(index,part) != null) throw malformed();
                } else if ("text".equals(block.path("type").asText())) token(block.path("text").asText(""));
            }
            case "content_block_delta" -> {
                if ("text_delta".equals(delta.path("type").asText())) token(delta.path("text").asText(""));
                if ("input_json_delta".equals(delta.path("type").asText())) {
                    var part = parts.get(index);
                    if (part == null || part.closed) throw malformed();
                    part.args.append(delta.path("partial_json").asText(""));
                }
            }
            case "content_block_stop" -> {
                if (parts.containsKey(index)) parts.get(index).closed = true;
            }
            case "message_delta" -> truncated = "max_tokens".equals(delta.path("stop_reason").asText());
            case "message_stop" -> { return true; }
            case "error" -> throw malformed();
        }
        return false;
    }

    private ProviderResponse finish() throws ProviderFailure {
        if (truncated && !parts.isEmpty()) throw malformed();
        List<ToolCall> calls = new ArrayList<>();
        for (var part : parts.values()) {
            if (part.initial != null && !part.closed) throw malformed();
            var args = part.args.isEmpty() ? part.initial : json(part.args.toString());
            if (args == null) throw malformed();
            calls.add(tool(part.id, part.name, args));
        }
        return result(text.toString(), calls,usage);
    }
}
