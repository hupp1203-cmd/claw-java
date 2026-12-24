package com.claw.core;

import com.claw.core.model.Conversation;
import com.claw.core.model.Message;
import java.util.*;

/** Build a bounded provider view without mutating the session's original tool outputs. */
public final class ContextBuilder {
    public static final int DEFAULT_INPUT_BUDGET = 64_000;

    public record Snapshot(List<Message> messages, int tokens, int trimmed) {}

    public static Snapshot build(Conversation conversation, int budget) {
        var messages = new ArrayList<>(conversation.buildModelMessages());
        validate(messages);
        int tokens = conversation.estimateTokens();
        int trimmed = 0;
        for (int i = 0; tokens > budget && i < messages.size(); i++) {
            Message message = messages.get(i);
            String text = message.textContent();
            if (message.role() == Message.Role.TOOL && text != null && text.length() > 512) {
                var shorter = Message.tool(message.toolCallId(), text.substring(0, 256)
                        + "\n[...tool output trimmed for context...]\n" + text.substring(text.length() - 128));
                tokens += TokenCounter.countMessage(shorter) - TokenCounter.countMessage(message);
                messages.set(i, shorter);
                trimmed++;
            }
        }
        if (tokens > budget)
            throw new AgentLoop.AgentLoopException("Input exceeds " + budget + " estimated tokens. "
                    + "Use /compact, /clear or a shorter prompt.");
        return new Snapshot(List.copyOf(messages), tokens, trimmed);
    }

    /** A single recovery view for server context errors. Keep the original stored history unchanged. */
    static List<Message> reduced(List<Message> messages) {
        int firstUser = -1, lastUser = -1;
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).role() == Message.Role.USER) {
                if (firstUser < 0) firstUser = i;
                lastUser = i;
            }
        }
        if (firstUser < 0) return messages;
        var reduced = new ArrayList<>(messages);
        if (lastUser > firstUser + 2) {
            reduced.subList(firstUser + 1,lastUser).clear();
            reduced.add(firstUser + 1,Message.assistant("[Older turns omitted due to model context limit.]"));
        }
        for (int i = 0; i < reduced.size(); i++) {
            var message = reduced.get(i);
            String text = message.textContent();
            if (message.role() == Message.Role.TOOL && text != null && text.length() > 512) {
                reduced.set(i,Message.tool(message.toolCallId(),text.substring(0,256) + "\n[Tool result shortened]"));
            }
        }
        validate(reduced);
        return TokenCounter.countMessages(reduced) < TokenCounter.countMessages(messages)
                ? List.copyOf(reduced) : messages;
    }

    public static void validate(List<Message> messages) {
        Set<String> pending = new HashSet<>();
        for (Message message : messages) {
            if (message.role() == Message.Role.TOOL) {
                if (!pending.remove(message.toolCallId()) || message.hasToolCalls())
                    throw new IllegalArgumentException("Orphan or duplicate tool result");
                continue;
            }
            if (!pending.isEmpty() || message.toolCallId() != null)
                throw new IllegalArgumentException("Missing or misplaced tool result");
            if (message.hasToolCalls() && message.role() != Message.Role.ASSISTANT)
                throw new IllegalArgumentException("Only assistants can request tools");
            for (var call : message.toolCalls()) {
                if (call.id().isBlank() || call.name().isBlank() || !pending.add(call.id()))
                    throw new IllegalArgumentException("Missing or duplicate tool call identifier");
            }
        }
        if (!pending.isEmpty()) throw new IllegalArgumentException("Missing tool result");
    }
}
