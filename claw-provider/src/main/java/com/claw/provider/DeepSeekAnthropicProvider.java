package com.claw.provider;

import com.claw.core.ClawConfig;
import java.util.List;

public final class DeepSeekAnthropicProvider extends HttpProvider {
    public static final String MODEL_PRO = "deepseek-v4-pro[1m]";
    public static final String MODEL_FLASH = "deepseek-v4-flash";

    public DeepSeekAnthropicProvider() { this(null); }
    public DeepSeekAnthropicProvider(String key) { super(key); }

    @Override public String name() { return "deepseek"; }
    @Override protected boolean anthropic() { return true; }
    @Override protected String envVarName() { return "DEEPSEEK_API_KEY"; }
    @Override protected String apiUrl() {
        return ClawConfig.trusted("DEEPSEEK_ANTHROPIC_ENDPOINT", "https://api.deepseek.com/anthropic/v1/messages");
    }
    @Override public List<String> supportedModels() { return List.of(MODEL_PRO, MODEL_FLASH); }
}
