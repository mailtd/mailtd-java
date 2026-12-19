package io.github.mailtd;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class Transport {
    static final ObjectMapper JSON = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(10)).build();

    private final URI base;
    private final String token;
    final Duration timeout;
    private final int maxRetries;

    Transport(URI base, String token, Duration timeout, int maxRetries) {
        this.base = base;
        this.token = token;
        this.timeout = timeout;
        this.maxRetries = maxRetries;
    }

    boolean isGuest() { return token == null; }

    boolean hasPersonalCredential() {
        return !isGuest() && (token.startsWith("td_") || token.startsWith("tm_pro_"));
    }

    static String segment(String value) {
        if (value == null || value.isBlank() || value.equals(".") || value.equals("..")) {
            throw new IllegalArgumentException("Expected a nonempty path segment");
        }
        return encode(value);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private HttpRequest.Builder request(String path, Map<String, ?> query, String accept, Duration limit) {
        StringJoiner params = new StringJoiner("&", "?", "").setEmptyValue("");
        query.forEach((key, value) -> params.add(encode(key) + "=" + encode(value.toString())));
        var builder = HttpRequest.newBuilder(URI.create(base + path + params)).timeout(limit)
                .header("User-Agent", MailTd.USER_AGENT).header("Accept", accept);
        if (!isGuest()) builder.header("Authorization", "Bearer " + token);
        return builder;
    }

    JsonNode get(String path) throws IOException, InterruptedException {
        return get(path, Map.of());
    }

    JsonNode get(String path, Map<String, ?> query) throws IOException, InterruptedException {
        return get(path, query, timeout, true);
    }

    JsonNode get(String path, Map<String, ?> query, Duration limit, boolean retry)
            throws IOException, InterruptedException {
        var req = request(path, query, "application/json", limit).GET().build();
        JsonNode result = decode(send(req, retry && !query.containsKey("delete")));
        if (result.isMissingNode() || result.isNull()) {
            throw new IOException("Missing JSON response for GET request");
        }
        return result;
    }

    JsonNode write(String method, String path, Object body) throws IOException, InterruptedException {
        return write(method, path, Map.of(), body);
    }

    JsonNode write(String method, String path, Map<String, ?> query, Object body)
            throws IOException, InterruptedException {
        return decode(writeResponse(method, path, query, body));
    }

    HttpResponse<byte[]> writeResponse(String method, String path, Map<String, ?> query, Object body)
            throws IOException, InterruptedException {
        var builder = request(path, query, "application/json", timeout);
        var publisher = HttpRequest.BodyPublishers.noBody();
        if (body != null) {
            boolean raw = body instanceof byte[];
            builder.header("Content-Type", raw ? "message/rfc822" : "application/json");
            publisher = HttpRequest.BodyPublishers.ofByteArray(raw ? (byte[]) body : JSON.writeValueAsBytes(body));
        }
        return send(builder.method(method, publisher).build(), false);
    }

    byte[] bytes(String path, String accept) throws IOException, InterruptedException {
        return send(request(path, Map.of(), accept, timeout).GET().build(), true).body();
    }

    static JsonNode decode(HttpResponse<byte[]> response) throws IOException {
        if (response.statusCode() == 204 || response.body().length == 0) return MissingNode.getInstance();
        return JSON.readTree(response.body());
    }

    private HttpResponse<byte[]> send(HttpRequest req, boolean retry) throws IOException, InterruptedException {
        long millis = Math.max(1, req.timeout().orElseThrow().toMillis());
        for (int attempt = 0; ; attempt++) {
            if (Thread.interrupted()) throw new InterruptedException();
            // Cover the body transfer as well as the response headers on JDK 17.
            var future = HTTP.sendAsync(req, HttpResponse.BodyHandlers.ofByteArray());
            HttpResponse<byte[]> response;
            try {
                response = future.get(millis, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                throw new HttpTimeoutException("Mail.td request timed out");
            } catch (InterruptedException e) {
                future.cancel(true);
                throw e;
            } catch (ExecutionException e) {
                if (e.getCause() instanceof IOException io) throw io;
                throw new IOException("Mail.td transport failed", e.getCause());
            }
            int status = response.statusCode();
            if (status >= 200 && status < 300) return response;
            if (retry && attempt < maxRetries && (status == 429 || status == 503)) {
                long delay = retryDelay(response.headers(), attempt);
                // Surface a long cooldown rather than retrying earlier than requested.
                if (delay <= 30_000) {
                    Thread.sleep(delay);
                    continue;
                }
            }
            throw error(status, response.headers(), response.body());
        }
    }

    static long retryDelay(HttpHeaders headers, int attempt) {
        String hint = headers.firstValue("Retry-After")
                .or(() -> headers.firstValue("RateLimit-Reset")).orElse("").strip();
        if (hint.matches("[0-9]+")) {
            if (hint.length() > 9) return Long.MAX_VALUE;
            return Long.parseLong(hint) * 1000;
        }
        if (!hint.isEmpty()) {
            try {
                var date = ZonedDateTime.parse(hint, DateTimeFormatter.RFC_1123_DATE_TIME);
                return Math.max(0, Duration.between(Instant.now(), date.toInstant()).toMillis());
            } catch (DateTimeParseException ignored) {
                // Unparseable server hint: use the bounded client backoff.
            }
        }
        return Math.min(30_000, 500L << attempt);
    }

    private static ApiException error(int status, HttpHeaders headers, byte[] payload) {
        JsonNode body;
        try {
            body = JSON.readTree(payload);
        } catch (IOException notJson) {
            // A proxy may return HTML. Keep HTTP status and request ID without echoing the page.
            body = MissingNode.getInstance();
        }
        return new ApiException(status, "http_" + status, body, headers);
    }

    MessageStream stream(String path) throws IOException, InterruptedException {
        var req = request(path, Map.of(), "text/event-stream", timeout).GET().build();
        HttpResponse<InputStream> response = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
        var headers = response.headers();
        String media = headers.firstValue("Content-Type").orElse("").split(";", 2)[0].trim();
        if (response.statusCode() == 200 && media.equalsIgnoreCase("text/event-stream")) {
            return new MessageStream(response.body(), headers);
        }
        try (var body = response.body()) {
            if (response.statusCode() != 200) throw error(response.statusCode(), headers, body.readNBytes(65536));
            throw new IOException("Expected text/event-stream");
        }
    }
}
