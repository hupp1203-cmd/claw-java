package com.claw.cli;

import com.claw.core.model.Message;
import com.claw.core.model.ToolCall;
import com.claw.provider.*;
import java.util.*;
import java.util.function.Consumer;

/** Deterministic offline walkthrough. Never contacts a service, writes files or invokes Bash. */
final class DemoProvider implements Provider {
    public String name() { return "demo"; }
    public List<String> supportedModels() { return List.of("offline-demo"); }

    public ProviderResponse complete(ProviderRequest request) {
        var last = request.messages().getLast();
        if (last.role() == Message.Role.TOOL)
            return new ProviderResponse.TextResponse("[Offline demo] Workspace scan:\n" + last.textContent());
        if (request.tools().stream().anyMatch(t -> t.name().equals("find")))
            return new ProviderResponse.ToolCallResponse(List.of(new ToolCall(UUID.randomUUID().toString(),
                    "find", Map.of("glob","*", "maxResults",10))));
        return new ProviderResponse.TextResponse("[Offline demo] Local walkthrough without a language model.");
    }

    public void completeStreaming(ProviderRequest request, Consumer<String> tokens,
                                  Consumer<ProviderResponse> complete) {
        var result = complete(request);
        if (tokens != null) tokens.accept(result.content());
        if (complete != null) complete.accept(result);
    }
}
