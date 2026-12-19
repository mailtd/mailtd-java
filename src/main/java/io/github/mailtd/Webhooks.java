package io.github.mailtd;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.Map;

import static io.github.mailtd.Transport.segment;

/** Outbound webhooks and inbound endpoints. Store new signing secrets securely. */
public final class Webhooks {
    private final Transport api;

    Webhooks(Transport api) {
        this.api = api;
    }

    public JsonNode list() throws IOException, InterruptedException {
        return api.get("/webhooks");
    }

    public JsonNode get(String webhookId) throws IOException, InterruptedException {
        return api.get("/webhooks/" + segment(webhookId));
    }

    public JsonNode create(Map<String, ?> settings) throws IOException, InterruptedException {
        return api.write("POST", "/webhooks", settings);
    }

    public JsonNode update(String webhookId, Map<String, ?> changes) throws IOException, InterruptedException {
        return api.write("PUT", "/webhooks/" + segment(webhookId), changes);
    }

    public void delete(String webhookId) throws IOException, InterruptedException {
        api.write("DELETE", "/webhooks/" + segment(webhookId), null);
    }

    public JsonNode rotateSecret(String webhookId) throws IOException, InterruptedException {
        return api.write("POST", "/webhooks/" + segment(webhookId) + "/rotate", null);
    }

    public JsonNode enable(String webhookId) throws IOException, InterruptedException {
        return api.write("POST", "/webhooks/" + segment(webhookId) + "/enable", null);
    }

    public JsonNode disable(String webhookId) throws IOException, InterruptedException {
        return api.write("POST", "/webhooks/" + segment(webhookId) + "/disable", null);
    }

    public JsonNode deliveries(String webhookId) throws IOException, InterruptedException {
        return api.get("/webhooks/" + segment(webhookId) + "/deliveries");
    }

    public JsonNode test(String webhookId) throws IOException, InterruptedException {
        return api.write("POST", "/webhooks/" + segment(webhookId) + "/test", null);
    }

    public JsonNode listInbound() throws IOException, InterruptedException {
        return api.get("/inbound-endpoints");
    }

    public JsonNode getInbound(String endpointId) throws IOException, InterruptedException {
        return api.get("/inbound-endpoints/" + segment(endpointId));
    }

    public JsonNode createInbound(Map<String, ?> settings) throws IOException, InterruptedException {
        return api.write("POST", "/inbound-endpoints", settings);
    }

    public void deleteInbound(String endpointId) throws IOException, InterruptedException {
        api.write("DELETE", "/inbound-endpoints/" + segment(endpointId), null);
    }

    /** Pass null to let Mail.td generate the replacement signing secret. */
    public JsonNode rotateInboundSecret(String endpointId, String signingSecret)
            throws IOException, InterruptedException {
        var payload = signingSecret == null ? null : Map.of("signing_secret", signingSecret);
        return api.write("POST", "/inbound-endpoints/" + segment(endpointId) + "/rotate", payload);
    }
}
