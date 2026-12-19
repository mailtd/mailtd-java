package io.github.mailtd;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;

import static io.github.mailtd.Transport.segment;

/** Team membership, usage and billing information for the authenticated workspace. */
public final class Workspace {
    private final Transport api;

    Workspace(Transport api) {
        this.api = api;
    }

    public enum Role { ADMIN, MEMBER, VIEWER }

    public JsonNode listTeams() throws IOException, InterruptedException {
        return api.get("/teams");
    }

    public JsonNode listMembers() throws IOException, InterruptedException {
        return api.get("/team/members");
    }

    public JsonNode inviteMember(String email, Role role) throws IOException, InterruptedException {
        return api.write("POST", "/team/members", Map.of("email", email, "role", role.name().toLowerCase(Locale.ROOT)));
    }

    public JsonNode updateMemberRole(String memberId, Role role) throws IOException, InterruptedException {
        return api.write("PATCH", "/team/members/" + segment(memberId),
                Map.of("role", role.name().toLowerCase(Locale.ROOT)));
    }

    public void removeMember(String memberId) throws IOException, InterruptedException {
        api.write("DELETE", "/team/members/" + segment(memberId), null);
    }

    public JsonNode plan() throws IOException, InterruptedException {
        return api.get("/billing/plan");
    }

    public JsonNode stats(int days) throws IOException, InterruptedException {
        return api.get("/team/stats", Map.of("days", days));
    }
}
