package com.claw.provider;

import com.claw.core.ClawConfig;
import java.util.List;

public final class AnthropicProvider extends HttpProvider {
    public AnthropicProvider() { this(null); }
    public AnthropicProvider(String key) { super(key); }

    @Override public String name() { return "anthropic"; }
    @Override protected boolean anthropic() { return true; }
    @Override protected String envVarName() { return "ANTHROPIC_API_KEY"; }
    @Override protected String apiUrl() {
        return ClawConfig.trusted("ANTHROPIC_API_ENDPOINT", "https://api.anthropic.com/v1/messages");
    }
    @Override public List<String> supportedModels() {
        return List.of("claude-sonnet-4-20250514","claude-opus-4-20250514","claude-3-5-haiku-20241022");
    }
}
