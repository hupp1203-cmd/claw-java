package com.claw.core;

import java.io.IOException;

/** Stable categories shared by HTTP adapters and the retry policy. Never embeds a response body. */
public final class ProviderFailure extends IOException {
    public enum Kind { AUTH, INVALID_REQUEST, CONTEXT_LIMIT, RATE_LIMIT, SERVER, NETWORK, PROTOCOL, TIMEOUT }
    private final Kind kind;
    private final long retryAfterMillis;

    public ProviderFailure(Kind kind, String message, long retryAfterMillis) {
        super(message);
        this.kind = kind;
        this.retryAfterMillis = retryAfterMillis;
    }

    public Kind kind() { return kind; }
    public boolean retryable() {
        return switch (kind) {
            case RATE_LIMIT, SERVER, NETWORK, TIMEOUT -> true;
            default -> false;
        };
    }
    public long retryAfterMillis() { return retryAfterMillis; }
}
