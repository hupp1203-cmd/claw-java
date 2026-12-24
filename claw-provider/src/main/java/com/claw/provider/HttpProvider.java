package com.claw.provider;

import com.claw.core.ClawConfig;
import com.claw.core.ProviderFailure;
import com.claw.core.ProviderFailure.Kind;
import okhttp3.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** One cancellable HTTP path for JSON and SSE, without an implicit second request on failure. */
abstract class HttpProvider implements Provider {
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(Duration.ofSeconds(30)).readTimeout(Duration.ofSeconds(120))
            .callTimeout(Duration.ofSeconds(120)).retryOnConnectionFailure(false)
            .followRedirects(false).build();
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private final String key;

    HttpProvider(String key) {
        this.key = key == null || key.isBlank() ? ClawConfig.require(envVarName()) : key;
    }

    protected abstract String envVarName();
    protected abstract String apiUrl();
    protected boolean anthropic() { return false; }

    @Override public ProviderResponse complete(ProviderRequest request) throws IOException, InterruptedException {
        return send(request, false, null);
    }

    @Override public void completeStreaming(ProviderRequest request, Consumer<String> tokens,
                                             Consumer<ProviderResponse> complete) throws IOException, InterruptedException {
        ProviderResponse response = send(request, true, tokens);
        if (complete != null) complete.accept(response);
    }

    private ProviderResponse send(ProviderRequest request, boolean stream, Consumer<String> tokens)
            throws IOException, InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
        var body = RequestCodec.encode(request, anthropic(), stream);
        if (name().equals("deepseek") && anthropic()) body.putObject("thinking").put("type","disabled");
        if (stream && !anthropic() && (apiUrl().equals("https://api.openai.com/v1/chat/completions")
                || apiUrl().equals("https://api.deepseek.com/v1/chat/completions")))
            body.putObject("stream_options").put("include_usage",true);
        var builder = new Request.Builder().url(apiUrl())
                .post(RequestBody.create(body.toString(), JSON));
        if (anthropic()) builder.header("anthropic-version","2023-06-01");
        if (name().equals("anthropic")) builder.header("x-api-key",key);
        else builder.header("Authorization","Bearer " + key);
        if (stream) builder.header("Accept","text/event-stream");
        var call = CLIENT.newCall(builder.build());
        var task = new FutureTask<>(() -> {
            try (Response response = call.execute()) {
                if (!response.isSuccessful()) {
                    if (response.code() == 400 && response.body() != null) {
                        String error = response.peekBody(8192).string();
                        if (error.contains("context_length_exceeded") || error.contains("prompt is too long")
                                || error.contains("maximum context length"))
                            throw new ProviderFailure(Kind.CONTEXT_LIMIT, "Model context limit exceeded",0);
                    }
                    throw httpError(response.code(),response.header("Retry-After"));
                }
                var payload = response.body();
                if (payload == null) throw ProviderResponse.malformed();
                if (stream && (payload.contentType() == null || !payload.contentType().subtype().contains("json"))) {
                    return new StreamDecoder(token -> {
                        if (tokens != null && !call.isCanceled()) tokens.accept(token);
                    }).read(payload.source());
                }
                byte[] bytes = payload.byteStream().readNBytes(16 * 1024 * 1024 + 1);
                if (bytes.length > 16 * 1024 * 1024) throw ProviderResponse.malformed();
                var result = ProviderResponse.parse(new String(bytes, StandardCharsets.UTF_8));
                if (tokens != null && !call.isCanceled()) tokens.accept(result.content());
                return result;
            }
        });
        Thread.startVirtualThread(task);
        try {
            return task.get();
        } catch (InterruptedException e) {
            call.cancel();
            task.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ProviderFailure failure) throw failure;
            if (cause instanceof InterruptedIOException) throw new ProviderFailure(Kind.TIMEOUT,"Provider timed out",0);
            if (cause instanceof IOException) throw new ProviderFailure(Kind.NETWORK,
                    "Provider connection failed (" + cause.getClass().getSimpleName() + ")",0);
            throw ProviderResponse.malformed();
        }
    }

    static ProviderFailure httpError(int code, String retryAfter) {
        Kind kind = switch (code) {
            case 401,403 -> Kind.AUTH;
            case 408 -> Kind.TIMEOUT;
            case 413 -> Kind.CONTEXT_LIMIT;
            case 429 -> Kind.RATE_LIMIT;
            default -> code >= 500 ? Kind.SERVER : Kind.INVALID_REQUEST;
        };
        long delay = 0;
        if (retryAfter != null) {
            try {
                delay = TimeUnit.SECONDS.toMillis(Long.parseLong(retryAfter));
            } catch (NumberFormatException e) {
                try {
                    delay = Duration.between(Instant.now(),
                            ZonedDateTime.parse(retryAfter, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).toMillis();
                } catch (DateTimeException ignored) { /* use default exponential delay */ }
            }
        }
        return new ProviderFailure(kind, "Provider HTTP " + code + " (" + kind + ")", delay);
    }
}
