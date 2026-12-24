package com.claw.provider;

import com.claw.core.model.Message;
import com.fasterxml.jackson.databind.node.*;
import java.io.IOException;
import java.util.Locale;

import static com.claw.provider.ProviderResponse.MAPPER;

/** Only wire-format differences live here. Tool result groups must follow their assistant turn. */
final class RequestCodec {
    static ObjectNode encode(ProviderRequest request, boolean anthropic, boolean stream) throws IOException {
        var body = MAPPER.createObjectNode().put("model", request.model());
        boolean reasoning = !anthropic && request.model().matches("o[134](-.*)?|gpt-5.*");
        body.put(reasoning ? "max_completion_tokens" : "max_tokens",
                request.maxTokens() > 0 ? request.maxTokens() : 4096);
        if (!anthropic && !reasoning && request.temperature() >= 0) body.put("temperature", request.temperature());
        if (stream) body.put("stream", true);
        var messages = body.putArray("messages");
        ArrayNode results = null;
        for (var message : request.messages()) {
            String text = message.textContent() == null ? "" : message.textContent();
            if (anthropic && message.role() == Message.Role.SYSTEM) {
                body.put("system", body.has("system") ? body.path("system").asText() + "\n" + text : text);
                continue;
            }
            if (anthropic && message.role() == Message.Role.TOOL) {
                if (results == null) results = messages.addObject().put("role","user").putArray("content");
                var result = results.addObject().put("type","tool_result")
                        .put("tool_use_id",message.toolCallId()).put("content",text);
                if (text.startsWith("[ERROR]")) result.put("is_error",true);
                continue;
            }
            results = null;
            var node = messages.addObject().put("role",message.role().name().toLowerCase(Locale.ROOT));
            if (message.toolCallId() != null) node.put("tool_call_id",message.toolCallId());
            if (!message.contentBlocks().isEmpty()) {
                var content = node.putArray("content");
                for (var block : message.contentBlocks()) {
                    switch (block) {
                        case Message.TextBlock t -> content.addObject().put("type","text").put("text",t.text());
                        case Message.ImageBlock image -> {
                            var src = image.source();
                            if (anthropic) content.addObject().put("type","image").putObject("source")
                                    .put("type","base64").put("media_type",src.mediaType()).put("data",src.data());
                            else content.addObject().put("type","image_url").putObject("image_url")
                                    .put("url","data:" + src.mediaType() + ";base64," + src.data());
                        }
                    }
                }
            } else if (anthropic && message.hasToolCalls()) {
                var content = node.putArray("content");
                if (!text.isBlank()) content.addObject().put("type","text").put("text",text);
                for (var call : message.toolCalls())
                    content.addObject().put("type","tool_use").put("id",call.id()).put("name",call.name())
                            .set("input",MAPPER.valueToTree(call.arguments()));
            } else {
                node.put("content",text);
                if (message.hasToolCalls()) {
                    var calls = node.putArray("tool_calls");
                    for (var call : message.toolCalls())
                        calls.addObject().put("type","function").put("id",call.id()).putObject("function")
                                .put("name",call.name()).put("arguments",MAPPER.writeValueAsString(call.arguments()));
                }
            }
        }
        if (request.tools() != null && !request.tools().isEmpty()) {
            var tools = body.putArray("tools");
            for (var tool : request.tools()) {
                var item = tools.addObject();
                if (!anthropic) item = item.put("type","function").putObject("function");
                item.put("name",tool.name()).put("description",tool.description())
                        .set(anthropic ? "input_schema" : "parameters", MAPPER.valueToTree(tool.parameters()));
            }
        }
        return body;
    }
}
