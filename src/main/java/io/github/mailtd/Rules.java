package io.github.mailtd;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.Map;

import static io.github.mailtd.Transport.segment;

/** Routing rules for a single private domain. */
public final class Rules {
    private final Transport api;
    private final String path;

    Rules(Transport api, String path) {
        this.api = api;
        this.path = path;
    }

    public JsonNode list() throws IOException, InterruptedException {
        return api.get(path);
    }

    public JsonNode get(String ruleId) throws IOException, InterruptedException {
        return api.get(path + "/" + segment(ruleId));
    }

    public JsonNode create(Map<String, ?> settings) throws IOException, InterruptedException {
        return api.write("POST", path, settings);
    }

    public JsonNode update(String ruleId, Map<String, ?> changes) throws IOException, InterruptedException {
        return api.write("PUT", path + "/" + segment(ruleId), changes);
    }

    public void delete(String ruleId) throws IOException, InterruptedException {
        api.write("DELETE", path + "/" + segment(ruleId), null);
    }

    public JsonNode enable(String ruleId) throws IOException, InterruptedException {
        return api.write("POST", path + "/" + segment(ruleId) + "/enable", null);
    }

    public JsonNode disable(String ruleId) throws IOException, InterruptedException {
        return api.write("POST", path + "/" + segment(ruleId) + "/disable", null);
    }

    public JsonNode deliveries(String ruleId) throws IOException, InterruptedException {
        return api.get(path + "/" + segment(ruleId) + "/deliveries");
    }
}
