package com.claw.provider;

import com.claw.core.ProviderFailure;
import com.claw.core.model.ToolCall;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import java.util.*;

/** Text accompanying a tool request is part of the next turn's history as well. */
public sealed interface ProviderResponse {
    ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    String content();
    Usage usage();
    record TextResponse(String content, Usage usage) implements ProviderResponse {
        public TextResponse(String content) { this(content,null); }
    }
    record ToolCallResponse(String content, List<ToolCall> toolCalls, Usage usage) implements ProviderResponse {
        public ToolCallResponse(String content, List<ToolCall> toolCalls) { this(content,toolCalls,null); }
        public ToolCallResponse(List<ToolCall> calls) { this("", calls); }
        public ToolCallResponse { toolCalls = List.copyOf(toolCalls); }
    }

    static ProviderFailure malformed() {
        return new ProviderFailure(ProviderFailure.Kind.PROTOCOL, "Malformed or incomplete model response", 0);
    }

    static JsonNode json(String raw) throws ProviderFailure {
        try {
            return MAPPER.readTree(raw);
        } catch (Exception e) {
            throw malformed();
        }
    }

    static ToolCall tool(String id, String name, JsonNode args) throws ProviderFailure {
        if (id.isBlank() || name.isBlank() || !args.isObject()) throw malformed();
        try {
            return new ToolCall(id, name, MAPPER.convertValue(args, new TypeReference<Map<String,Object>>() {}));
        } catch (RuntimeException e) {
            throw malformed();
        }
    }

    static ProviderResponse result(String text, List<ToolCall> calls, Usage usage) throws ProviderFailure {
        if (!calls.isEmpty()) return new ToolCallResponse(text, calls,usage);
        if (text.isEmpty()) throw malformed();
        return new TextResponse(text,usage);
    }

    static ProviderResponse parse(String raw) throws ProviderFailure {
        JsonNode root = json(raw);
        var calls = new ArrayList<ToolCall>();
        var text = new StringBuilder();
        if (root.path("content").isArray()) {
            for (var block : root.path("content")) {
                switch (block.path("type").asText()) {
                    case "text" -> text.append(block.path("text").asText(""));
                    case "tool_use" -> calls.add(tool(block.path("id").asText(""),
                            block.path("name").asText(""), block.path("input")));
                }
            }
            if ("max_tokens".equals(root.path("stop_reason").asText()) && !calls.isEmpty()) throw malformed();
        } else {
            var choice = root.path("choices").path(0);
            var message = choice.path("message");
            text.append(message.path("content").asText(""));
            for (var call : message.path("tool_calls")) {
                var fn = call.path("function");
                calls.add(tool(call.path("id").asText(""), fn.path("name").asText(""),
                        json(fn.path("arguments").asText(""))));
            }
            if ("length".equals(choice.path("finish_reason").asText()) && !calls.isEmpty()) throw malformed();
        }
        return result(text.toString(), calls,Usage.update(null,root.path("usage")));
    }
}
