package io.github.mailtd;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static io.github.mailtd.Transport.JSON;
import static io.github.mailtd.Transport.segment;

/** Private email testing. Use a domain returned by listDomains() or "private" for aggregate reads. */
public final class CatchAll {
    private final Transport api;

    CatchAll(Transport api) {
        this.api = api;
    }

    public record Domain(long domainId, String domain, String status, boolean isHostedSubdomain,
                         String createdAt, String verifiedAt, String verifyToken, JsonNode dnsRecords) {
        @Override public String toString() {
            return "Domain[domain=" + domain + ", status=" + status + "]";
        }
    }

    public record DomainList(List<Domain> domains, int maxCustomDomains, int customDomainsUsed) {
        public DomainList {
            domains = List.copyOf(domains);
        }

        public Optional<Domain> activeHostedDomain() {
            return domains.stream()
                    .filter(d -> d.isHostedSubdomain() && "active".equals(d.status()))
                    .findFirst();
        }
    }

    public record Attachment(String attId, String filename, String contentType,
                             String contentDisposition, long decodedSize) {}

    /** List responses omit the body by default. Fetch the message by ID for the full content. */
    public record Message(String id, long domainId, String domain, String to, String from,
                          String subject, long rawSize, String time, List<String> tags,
                          String textPlain, String textHtml, JsonNode headers, List<Attachment> attachments) {}

    public record Page(String domain, String to, @JsonProperty("msgs") List<Message> messages, String nextCursor) {
        public Page {
            messages = List.copyOf(messages);
        }
    }

    /** A DROP rule can finish injection without storing a message. In that case id is absent. */
    public record Injection(String status, boolean dropped, String id, String domain, String to) {
        public Injection {
            if (!dropped && (id == null || id.isBlank())) {
                throw new IllegalArgumentException("Missing injected message ID");
            }
        }
    }

    public DomainList listDomains() throws IOException, InterruptedException {
        return JSON.treeToValue(api.get("/domains"), DomainList.class);
    }

    public Domain createDomain(String domain) throws IOException, InterruptedException {
        return JSON.treeToValue(api.write("POST", "/domains", Map.of("domain", domain)), Domain.class);
    }

    public Domain getDomain(String domain) throws IOException, InterruptedException {
        return JSON.treeToValue(api.get(domainPath(domain)), Domain.class);
    }

    public JsonNode verifyDomain(String domain) throws IOException, InterruptedException {
        return api.write("POST", domainPath(domain) + "/verify", null);
    }

    public JsonNode switchDomainMode(String domain, String targetMode) throws IOException, InterruptedException {
        return api.write("POST", domainPath(domain) + "/switch-mode", Map.of("target_mode", targetMode));
    }

    public JsonNode deleteDomain(String domain) throws IOException, InterruptedException {
        return api.write("DELETE", domainPath(domain), null);
    }

    /** Pass "*" for all inboxes. Supply the previous page's nextCursor as the cursor parameter. */
    public Page listMessages(String domain, String inbox, Map<String, ?> query)
            throws IOException, InterruptedException {
        if (query.containsKey("cursor") && query.containsKey("skip")) {
            throw new IllegalArgumentException("Use cursor or skip, not both");
        }
        Duration limit = api.timeout;
        if (query.containsKey("wait")) {
            String wait = query.get("wait").toString();
            if (!wait.matches("([1-9]|[1-5][0-9]|60)s")) {
                throw new IllegalArgumentException("Expected a wait between 1s and 60s");
            }
            Duration poll = Duration.ofSeconds(Long.parseLong(wait.substring(0, wait.length() - 1)) + 10);
            if (poll.compareTo(limit) > 0) limit = poll;
        }
        return JSON.treeToValue(api.get(inboxPath(domain, inbox), query, limit, true), Page.class);
    }

    /** One server-side long poll. An empty page at the end of the wait is a normal response. */
    public Optional<Message> waitForEmail(String domain, String inbox, int seconds)
            throws IOException, InterruptedException {
        return listMessages(domain, inbox, Map.of("wait", seconds + "s", "limit", 1)).messages().stream().findFirst();
    }

    public Injection injectEmail(String domain, String inbox, Map<String, ?> email)
            throws IOException, InterruptedException {
        return inject(domain, inbox, email);
    }

    public Injection injectRawEmail(String domain, String inbox, byte[] rfc822)
            throws IOException, InterruptedException {
        return inject(domain, inbox, rfc822);
    }

    private Injection inject(String domain, String inbox, Object payload) throws IOException, InterruptedException {
        if ("private".equalsIgnoreCase(domain) || "*".equals(inbox)) {
            throw new IllegalArgumentException("Injection requires an exact domain and inbox");
        }
        return JSON.treeToValue(api.write("POST", inboxPath(domain, inbox), Objects.requireNonNull(payload)),
                Injection.class);
    }

    /** Select a message without a network request. */
    public PrivateMessage message(String domain, String id) {
        return new PrivateMessage(api, domainPath(domain) + "/messages/" + segment(id));
    }

    /** Limit the message lookup to the named inbox. */
    public PrivateMessage message(String domain, String inbox, String id) {
        return new PrivateMessage(api, inboxPath(domain, inbox) + "/messages/" + segment(id));
    }

    public JsonNode deleteInbox(String domain, String inbox) throws IOException, InterruptedException {
        if ("*".equals(inbox)) throw new IllegalArgumentException("Use deleteAllInboxes explicitly");
        return api.write("DELETE", inboxPath(domain, inbox), null);
    }

    public JsonNode deleteAllInboxes(String domain) throws IOException, InterruptedException {
        return api.write("DELETE", domainPath(domain) + "/inboxes", null);
    }

    /** Open one SSE connection. Close it with try-with-resources. */
    public MessageStream streamMessages(String domain, String inbox) throws IOException, InterruptedException {
        String path = domainPath(domain) + "/stream";
        return api.stream("*".equals(inbox) ? path : path + "/" + segment(inbox));
    }

    public Rules rules(String domain) {
        return new Rules(api, domainPath(domain) + "/rules");
    }

    public JsonNode startLoadTest(String domain, int durationMinutes) throws IOException, InterruptedException {
        return api.write("POST", domainPath(domain) + "/load-test/start", Map.of("duration_minutes", durationMinutes));
    }

    public JsonNode loadTestStatus(String domain) throws IOException, InterruptedException {
        return api.get(domainPath(domain) + "/load-test/status");
    }

    /** Require the session ID so a delayed stop cannot end a newer test. */
    public JsonNode stopLoadTest(String domain, String sessionId) throws IOException, InterruptedException {
        if (sessionId.isBlank()) throw new IllegalArgumentException("Missing load test session ID");
        return api.write("POST", domainPath(domain) + "/load-test/stop", Map.of("session_id", sessionId), null);
    }

    private static String domainPath(String domain) {
        return "/domains/" + segment(domain);
    }

    private static String inboxPath(String domain, String inbox) {
        return domainPath(domain) + "/inboxes/" + segment(inbox);
    }
}
