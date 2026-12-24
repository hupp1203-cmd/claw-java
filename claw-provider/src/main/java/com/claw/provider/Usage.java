package com.claw.provider;

import com.fasterxml.jackson.databind.JsonNode;

/** Provider-reported counters. OpenAI includes cache hits in prompt_tokens, Anthropic reports them separately. */
public record Usage(long inputTokens, long outputTokens, long cacheReadTokens, long cacheWriteTokens) {
    public static final Usage ZERO = new Usage(0,0,0,0);
    public Usage plus(Usage other) {
        return new Usage(inputTokens + other.inputTokens, outputTokens + other.outputTokens,
                cacheReadTokens + other.cacheReadTokens,cacheWriteTokens + other.cacheWriteTokens);
    }

    /** Anthropic message_delta counters are cumulative and may omit the input fields. */
    static Usage update(Usage previous, JsonNode data) {
        if (!data.isObject()) return previous;
        Usage last = previous == null ? ZERO : previous;
        if (data.has("prompt_tokens") || data.has("completion_tokens")) {
            long cached = data.path("prompt_tokens_details").path("cached_tokens")
                    .asLong(data.path("prompt_cache_hit_tokens").asLong());
            return new Usage(data.path("prompt_tokens").asLong(last.inputTokens),
                    data.path("completion_tokens").asLong(last.outputTokens),cached,0);
        }
        if (!data.has("input_tokens") && !data.has("output_tokens")) return previous;
        long read = data.path("cache_read_input_tokens").asLong(last.cacheReadTokens);
        long written = data.path("cache_creation_input_tokens").asLong(last.cacheWriteTokens);
        long plain = data.path("input_tokens").asLong(last.inputTokens-last.cacheReadTokens-last.cacheWriteTokens);
        return new Usage(plain + read + written,data.path("output_tokens").asLong(last.outputTokens),read,written);
    }
}
