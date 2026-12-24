package com.claw.tools.builtin;

import com.claw.tools.Tool;

import okhttp3.*;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

public class WebFetchTool implements Tool {
    private static final int DEFAULT_MAX_CHARS = 50_000;
    private static final int BODY_LIMIT = 1024 * 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .callTimeout(TIMEOUT)
            .followRedirects(false)
            .dns(host -> {
                var addresses = Dns.SYSTEM.lookup(host);
                if (addresses.stream().anyMatch(WebFetchTool::blocked))
                    throw new UnknownHostException("Access to private/internal addresses denied");
                return addresses;
            }).build();

    @Override
    public String name() {
        return "web_fetch";
    }

    @Override
    public String description() {
        return "Fetches a URL and returns stripped text content (HTML tags removed).";
    }

    @Override
    public Map<String, Object> parametersSchema() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "url", Map.of(
                    "type", "string",
                    "description", "HTTP(S) URL to fetch"
                ),
                "maxChars", Map.of(
                    "type", "integer",
                    "description", "Maximum characters to return",
                    "default", DEFAULT_MAX_CHARS
                )
            ),
            "required", List.of("url")
        );
    }

    @Override
    public String execute(Map<String, Object> arguments) throws Exception {
        String urlStr = (String) arguments.get("url");
        if (urlStr == null || urlStr.isBlank()) {
            return "Error: url parameter is required";
        }

        Object maxCharsArg = arguments.get("maxChars");
        int maxChars = (maxCharsArg instanceof Number n)
                ? n.intValue()
                : DEFAULT_MAX_CHARS;

        if (maxChars < 1 || maxChars > DEFAULT_MAX_CHARS)
            return "Error: maxChars must be between 1 and 50000";
        HttpUrl url = HttpUrl.parse(urlStr);
        for (int redirects = 0; redirects <= 5; redirects++) {
            if (url == null || !url.username().isEmpty() || !url.password().isEmpty())
                return "Error: Expected an HTTP(S) URL without credentials";
            if (Thread.interrupted()) throw new InterruptedException();
            // Check literal IPs as well as the DNS results used to make the connection.
            if (url.host().contains(":") || url.host().matches("[0-9.]+")) {
                if (blocked(InetAddress.getByName(url.host()))) return "Error: Private/internal address";
            }
            var request = new Request.Builder().url(url).header("User-Agent", "Claw-Java").build();
            try (var response = httpClient.newCall(request).execute()) {
                if (response.isRedirect() && response.header("Location") != null) {
                    var next = url.resolve(response.header("Location"));
                    if (next == null || (url.isHttps() && !next.isHttps())) return "Error: Invalid redirect";
                    url = next;
                    continue;
                }
                if (!response.isSuccessful()) return "Error: HTTP " + response.code();
                var body = response.body();
                if (body == null) return "Error: Empty response";
                byte[] bytes = body.byteStream().readNBytes(BODY_LIMIT + 1);
                String text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                if (body.contentType() != null && body.contentType().subtype().contains("html"))
                    text = text.replaceAll("<[^<>]*>", " ").replace("&nbsp;", " ").replaceAll("\\s+", " ").trim();
                if (text.isBlank()) return "Error: Empty response";
                return text.length() > maxChars || bytes.length > BODY_LIMIT
                        ? text.substring(0, Math.min(text.length(), maxChars)) + "\n... (truncated)" : text;
            }
        }
        return "Error: Too many redirects";
    }

    static boolean blocked(InetAddress address) {
        byte[] ip = address.getAddress();
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return true;
        if (ip.length == 16) return (ip[0] & 0xe0) != 0x20; // global unicast only
        return ip[0] == 0 || (ip[0] & 255) >= 240 || (ip[0] == 100 && (ip[1] & 192) == 64);
    }
}
