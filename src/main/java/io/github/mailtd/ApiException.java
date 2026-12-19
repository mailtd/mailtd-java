package io.github.mailtd;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.http.HttpHeaders;

/** An HTTP failure or a terminal error event from a private inbox stream. */
public final class ApiException extends IOException {
    private static final long serialVersionUID = 1L;

    private final int status;
    private final String code;
    private final String requestId;
    private final JsonNode details;
    private final transient HttpHeaders headers;

    ApiException(int status, String fallback, JsonNode body, HttpHeaders headers) {
        super(body.path("message").asText(""));
        this.status = status;
        this.code = body.path("error").asText(body.path("code").asText(fallback));
        this.requestId = body.path("request_id").asText(headers.firstValue("X-Request-Id").orElse(null));
        this.details = status == 200 ? body : body.path("details");
        this.headers = headers;
    }

    @Override
    public String getMessage() {
        String message = super.getMessage();
        if (!message.isBlank()) return message;
        String request = requestId == null ? "" : ", request " + requestId;
        return "Mail.td HTTP " + status + " (" + code + request + ")";
    }

    public int status() { return status; }
    public String code() { return code; }
    public String requestId() { return requestId; }
    public JsonNode details() { return details; }
    public HttpHeaders headers() { return headers; }
}
