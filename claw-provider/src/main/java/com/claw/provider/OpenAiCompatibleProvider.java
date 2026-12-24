package com.claw.provider;

public abstract class OpenAiCompatibleProvider extends HttpProvider {
    protected OpenAiCompatibleProvider() { this(null); }
    protected OpenAiCompatibleProvider(String key) { super(key); }
}
