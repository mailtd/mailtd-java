package io.github.mailtd;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;

import static io.github.mailtd.Transport.segment;

/** Manage API credentials. A new token is returned only at creation time. */
public final class Tokens {
    private final Transport api;

    Tokens(Transport api) {
        this.api = api;
    }

    public JsonNode list() throws IOException, InterruptedException {
        return api.get("/tokens");
    }

    public JsonNode get(String tokenId) throws IOException, InterruptedException {
        return api.get("/tokens/" + segment(tokenId));
    }

    public void revoke(String tokenId) throws IOException, InterruptedException {
        api.write("DELETE", "/tokens/" + segment(tokenId), null);
    }

    public enum Scope { READ, WRITE, ADMIN }

    public JsonNode createPersonal(String name) throws IOException, InterruptedException {
        return api.write("POST", "/tokens", Map.of("name", name, "access_mode", "personal_full"));
    }

    public JsonNode createScoped(String name, Scope scope) throws IOException, InterruptedException {
        return api.write("POST", "/tokens", Map.of(
                "name", name,
                "access_mode", "catchall_scoped",
                "scope", scope.name().toLowerCase(Locale.ROOT)));
    }
}
