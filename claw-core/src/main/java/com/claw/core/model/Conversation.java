package com.claw.core.model;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.claw.core.TokenCounter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Mutable container for the full conversation history.
 *
 * <p>Maintains an ordered list of {@link Message} objects and an optional
 * system prompt (injected as the first message when the conversation is
 * sent to the model). Provides a simple character-based token estimator
 * and a compaction mechanism to keep the context window manageable.</p>
 *
 * <h3>Token Estimation</h3>
 * Delegates to {@link com.claw.core.TokenCounter} which uses jtokkit's
 * CL100K_BASE encoding for accurate counting, falling back to the classic
 * {@code charCount / 4} heuristic if jtokkit is unavailable at runtime.
 *
 * <h3>Compaction</h3>
 * When {@link #shouldCompact(int)} returns {@code true} the caller should
 * invoke {@link #compact()} to summarize older messages and free space.
 */
public class Conversation {

    private static final Logger log = LoggerFactory.getLogger(Conversation.class);

    /** Default threshold (in characters) above which compaction is recommended. */
    public static final int DEFAULT_COMPACTION_THRESHOLD_CHARS = 100_000;

    private final List<Message> messages;
    private String systemPrompt;
    private final TaskBoard tasks = new TaskBoard();
    public TaskBoard tasks() { return tasks; }

    private final List<String> pins = new ArrayList<>();
    private int counted;
    private int cachedMessageTokens;

    public List<String> pins() { return List.copyOf(pins); }

    public void pin(String fact) {
        if (fact == null || fact.isBlank() || fact.length() > 2000 || pins.size() >= 20)
            throw new IllegalArgumentException("Use up to 20 nonempty facts of at most 2000 characters each");
        if (!pins.contains(fact)) pins.add(fact);
    }

    public void unpin(int index) { pins.remove(index); }

    private String effectivePrompt() {
        if (pins.isEmpty()) return systemPrompt;
        String prompt = Objects.requireNonNullElse(systemPrompt, "");
        if (!pins.isEmpty()) prompt += "\nPinned user facts:\n- " + String.join("\n- ", pins);
        return prompt;
    }

    private Message checklist() {
        return Message.user("Session checklist (task labels only):\n" + tasks.render());
    }
    private long cachedTotalChars;
    private boolean totalCharsDirty = true;

    /** Creates an empty conversation. */
    public Conversation() {
        this.messages = new ArrayList<>();
        this.systemPrompt = null;
    }

    /** Creates a conversation preloaded with the given messages. */
    public Conversation(List<Message> initialMessages) {
        this();
        this.messages.addAll(initialMessages);
    }

    // --- Message management ---

    /**
     * Appends a message to the end of the conversation.
     * @return this conversation (fluent API)
     */
    public Conversation addMessage(Message message) {
        Objects.requireNonNull(message, "message must not be null");
        messages.add(message);
        totalCharsDirty = true;
        log.debug("Added message role={} totalMessages={}", message.role(), messages.size());
        return this;
    }

    /** Appends multiple messages. */
    public Conversation addMessages(List<Message> batch) {
        for (var m : batch) addMessage(m);
        return this;
    }

    /** Returns an unmodifiable view of all messages (excluding the system prompt). */
    public List<Message> getMessages() {
        return Collections.unmodifiableList(messages);
    }

    /** Returns the number of messages in the conversation. */
    public int messageCount() {
        return messages.size();
    }

    /** Removes all messages from the conversation. */
    public void clear() {
        messages.clear();
        pins.clear();
        tasks.replace(List.of());
        counted = cachedMessageTokens = 0;
        totalCharsDirty = true;
    }

    // --- System prompt ---

    /** Sets the system prompt to inject at the start of every model call. */
    public void setSystemPrompt(String prompt) {
        this.systemPrompt = prompt;
        totalCharsDirty = true;
    }

    /** Returns the current system prompt, or {@code null} if none is set. */
    public String getSystemPrompt() {
        return systemPrompt;
    }

    /**
     * Builds the full message list for the model, with the system prompt
     * prepended as a {@link Message.Role#SYSTEM} message if one is configured.
     */
    public List<Message> buildModelMessages() {
        String prompt = effectivePrompt();
        var full = new ArrayList<Message>(messages.size() + 2);
        if (prompt != null && !prompt.isBlank()) full.add(Message.system(prompt));
        if (!tasks.items().isEmpty()) full.add(checklist());
        full.addAll(messages);
        return Collections.unmodifiableList(full);
    }

    // --- Token estimation ---

    /**
     * Estimates the total token count using {@link TokenCounter#countMessages(List)}
     * for accurate counting when jtokkit is available, falling back to the
     * classic {@code characterCount / 4} heuristic.
     *
     * <p>Includes text content, structured content blocks, and tool call
     * names/arguments. The system prompt is counted separately.</p>
     */
    public int estimateTokens() {
        while (counted < messages.size()) cachedMessageTokens += TokenCounter.countMessage(messages.get(counted++));
        String prompt = effectivePrompt();
        int taskTokens = tasks.items().isEmpty() ? 0 : TokenCounter.countMessage(checklist());
        return cachedMessageTokens + taskTokens + (prompt == null || prompt.isBlank() ? 0 : TokenCounter.count(prompt) + 4);
    }

    /** Total character count across all messages (for threshold checks). */
    public long totalCharacterCount() {
        if (totalCharsDirty) {
            cachedTotalChars = messages.stream().mapToLong(Conversation::messageCharCount).sum();
            if (systemPrompt != null) cachedTotalChars += systemPrompt.length();
            totalCharsDirty = false;
        }
        return cachedTotalChars;
    }

    private static long messageCharCount(Message m) {
        long count = 0;
        if (m.textContent() != null) {
            count += m.textContent().length();
        }
        for (var block : m.contentBlocks()) {
            if (block instanceof Message.TextBlock tb) {
                count += tb.text().length();
            }
        }
        for (var tc : m.toolCalls()) {
            count += tc.name().length();
            count += tc.arguments().toString().length();
        }
        return count;
    }

    // --- Compaction ---

    /**
     * Returns {@code true} when the conversation's character count exceeds
     * the given threshold, signalling that compaction should be performed.
     *
     * @param thresholdChars character count threshold (default: {@link #DEFAULT_COMPACTION_THRESHOLD_CHARS})
     */
    public boolean shouldCompact(int thresholdChars) {
        return totalCharacterCount() > thresholdChars;
    }

    /** Convenience overload using {@link #DEFAULT_COMPACTION_THRESHOLD_CHARS}. */
    public boolean shouldCompact() {
        return shouldCompact(DEFAULT_COMPACTION_THRESHOLD_CHARS);
    }

    /** Start at a user boundary, retaining at least keepRecent messages and their complete tool chains. */
    public int summaryEnd(int keepRecent) {
        if (messages.isEmpty() || messages.getFirst().role() != Message.Role.USER) return 0;
        int end = messages.size() - Math.max(1, keepRecent);
        while (end > 2 && messages.get(end).role() != Message.Role.USER) end--;
        return end > 2 ? end : 0;
    }

    public void replaceMiddle(int end, String summary) {
        if (end <= 2 || end >= messages.size() || messages.get(end).role() != Message.Role.USER
                || summary == null || summary.isBlank()) throw new IllegalArgumentException("Invalid compaction");
        messages.subList(1, end).clear();
        messages.add(1, Message.assistant("[History summary]\n" + summary));
        totalCharsDirty = true;
        counted = cachedMessageTokens = 0;
    }

    /** Bounded local digest, without sending an extra model request. */
    public void compact(int keepRecent) {
        int end = summaryEnd(keepRecent);
        if (end == 0) return;
        var notes = new java.util.ArrayDeque<String>();
        int length = 0;
        for (int i = end - 1; i >= 1 && length < 4000; i--) {
            Message message = messages.get(i);
            String text = Objects.requireNonNullElse(message.textContent(), "");
            if (message.role() == Message.Role.TOOL && !text.startsWith("[ERROR]")) continue;
            if (message.hasToolCalls()) text += " Tools: " + message.toolCalls().stream().map(ToolCall::name).toList();
            if (text.isBlank()) continue;
            String note = message.role() + ": " + text.substring(0, Math.min(400, text.length()));
            notes.addFirst(note);
            length += note.length();
        }
        replaceMiddle(end, notes.isEmpty() ? "Older tool results omitted." : String.join("\n", notes));
    }

    /** Convenience overload keeping 6 recent messages. */
    public void compact() {
        compact(6);
    }

    @Override
    public String toString() {
        return "Conversation{messages=%d, systemPromptSet=%s, estimatedTokens=%d}"
                .formatted(messages.size(), systemPrompt != null, estimateTokens());
    }
}
