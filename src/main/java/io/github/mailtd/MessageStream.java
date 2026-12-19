package io.github.mailtd;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static io.github.mailtd.Transport.JSON;

/**
 * Single-consumer SSE connection. Read from one thread and close from any thread to cancel.
 * The caller controls reconnection. No background queue or polling loop is created.
 */
public final class MessageStream implements Closeable {
    private static final int MAX_FRAME_BYTES = 64 * 1024;

    public record Event(String id, long domainId, String localPart, String sender, String subject,
                        long rawSize, List<String> tags) {}

    private final BufferedInputStream input;
    private final HttpHeaders headers;
    private final byte[] lineBytes = new byte[MAX_FRAME_BYTES];

    MessageStream(InputStream input, HttpHeaders headers) {
        this.input = new BufferedInputStream(input);
        this.headers = headers;
    }

    /**
     * Blocks until the next message. An incomplete frame never produces a message.
     * @throws ApiException on a terminal event, including a server-requested reconnect
     * @throws EOFException if the stream closes before the next complete event
     */
    public Event next() throws IOException {
        while (true) {
            String type = "message";
            StringBuilder data = new StringBuilder();
            int used = 0;
            int frameBytes = 0;
            while (true) {
                int b = input.read();
                if (b < 0) throw new EOFException("Mail.td event stream closed");
                if (++frameBytes > MAX_FRAME_BYTES) throw new IOException("SSE frame exceeds 64 KiB");
                if (b != '\n') {
                    lineBytes[used++] = (byte) b;
                    continue;
                }
                int end = used;
                if (end > 0 && lineBytes[end - 1] == '\r') end--;
                if (end == 0) break;
                String line = new String(lineBytes, 0, end, StandardCharsets.UTF_8);
                used = 0;
                if (line.startsWith("event:")) type = line.substring(6).trim();
                if (line.startsWith("data:")) {
                    data.append(line.substring(5)).append('\n');
                }
            }
            if (data.isEmpty()) continue;
            JsonNode payload = JSON.readTree(data.toString());
            switch (type) {
                case "message" -> {
                    if (payload.path("id").asText("").isBlank()) throw new IOException("Missing SSE message ID");
                    return JSON.treeToValue(payload, Event.class);
                }
                case "quota_exceeded", "error", "reconnect" -> throw new ApiException(200, type, payload, headers);
                default -> { /* Ignore extension events and keepalives. */ }
            }
        }
    }

    @Override
    public void close() throws IOException {
        input.close();
    }
}
