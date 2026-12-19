package io.github.mailtd;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static io.github.mailtd.Transport.JSON;
import static io.github.mailtd.Transport.segment;

/** A private message reference. Each operation fetches only the requested representation. */
public final class PrivateMessage {
    private final Transport api;
    private final String path;

    PrivateMessage(Transport api, String path) {
        this.api = api;
        this.path = path;
    }

    public CatchAll.Message get() throws IOException, InterruptedException {
        return JSON.treeToValue(api.get(path), CatchAll.Message.class);
    }

    /** Schedule deletion after the read. This operation is never retried. */
    public CatchAll.Message readAndDelete(String delay) throws IOException, InterruptedException {
        return JSON.treeToValue(api.get(path, Map.of("delete", delay)), CatchAll.Message.class);
    }

    public JsonNode headers() throws IOException, InterruptedException {
        return api.get(path + "/headers");
    }

    public JsonNode links() throws IOException, InterruptedException {
        return api.get(path + "/links");
    }

    public JsonNode linksFull() throws IOException, InterruptedException {
        return api.get(path + "/linksfull");
    }

    public JsonNode smtpLog() throws IOException, InterruptedException {
        return api.get(path + "/smtplog");
    }

    public String text() throws IOException, InterruptedException {
        return new String(api.bytes(path + "/text", "text/plain"), StandardCharsets.UTF_8);
    }

    public String textPlain() throws IOException, InterruptedException {
        return new String(api.bytes(path + "/textplain", "text/plain"), StandardCharsets.UTF_8);
    }

    public String textHtml() throws IOException, InterruptedException {
        return new String(api.bytes(path + "/texthtml", "text/html"), StandardCharsets.UTF_8);
    }

    public byte[] raw() throws IOException, InterruptedException {
        return api.bytes(path + "/raw", "message/rfc822");
    }

    public JsonNode attachments() throws IOException, InterruptedException {
        return api.get(path + "/attachments");
    }

    public byte[] downloadAttachment(String attachmentId) throws IOException, InterruptedException {
        return api.bytes(path + "/attachments/" + segment(attachmentId), "*/*");
    }

    public JsonNode delete() throws IOException, InterruptedException {
        return api.write("DELETE", path, null);
    }
}
