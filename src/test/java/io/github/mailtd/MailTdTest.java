package io.github.mailtd;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MailTdTest {
    private record Request(String method, String path, String auth, String userAgent,
                           String contentType, byte[] body, long receivedAt) {
        JsonNode json() throws IOException {
            return Transport.JSON.readTree(body);
        }
    }

    private record Response(int status, String contentType, byte[] body) {}

    private interface Reply {
        Response respond(Request request) throws IOException;
    }

    private final Queue<Request> requests = new ConcurrentLinkedQueue<>();
    private final Queue<Reply> responses = new ConcurrentLinkedQueue<>();
    private HttpServer server;
    private String base;
    private MailTd client;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                var request = new Request(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                        headers.getFirst("Authorization"), headers.getFirst("User-Agent"),
                        headers.getFirst("Content-Type"), exchange.getRequestBody().readAllBytes(), System.nanoTime());
                requests.add(request);
                Reply reply = responses.poll();
                if (reply == null) {
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                Response response = reply.respond(request);
                exchange.getResponseHeaders().set("Content-Type", response.contentType());
                exchange.getResponseHeaders().set("X-Request-Id", "req-1");
                exchange.getResponseHeaders().set("Retry-After", "0");
                if (response.status() == 302) exchange.getResponseHeaders().set("Location", "/unexpected");
                exchange.sendResponseHeaders(response.status(), response.status() == 204 ? -1 : response.body().length);
                exchange.getResponseBody().write(response.body());
            }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/gateway";
        client = MailTd.builder("td_test").baseUrl(base + "/").build();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void reply(int status, String json) {
        responses.add(request -> new Response(status, "application/json", json.getBytes(StandardCharsets.UTF_8)));
    }

    private void replyMailbox() {
        responses.add(request -> new Response(201, "application/json", Transport.JSON.writeValueAsBytes(
                Map.of("id", "a", "address", request.json().get("address"), "token", "mailbox-token"))));
    }

    private Request received(String method, String path) {
        return received(method, path, "Bearer td_test");
    }

    private Request received(String method, String path, String auth) {
        Request request = requests.remove();
        assertEquals(method, request.method());
        assertEquals("/gateway/api/v2" + path, request.path());
        assertEquals(auth, request.auth());
        assertEquals(MailTd.USER_AGENT, request.userAgent());
        return request;
    }

    private static final String DOMAINS = """
            {"domains":[{"domain":"first.test"},{"domain":" MX.test ","default":true}]}
            """;

    private static String challenge(int difficulty) {
        return """
                {"status":"retry","required_difficulty":%d,"token":"step-%d","expires_at":%d}
                """.formatted(difficulty, difficulty, Instant.now().getEpochSecond() + 300);
    }

    private static void checkProof(JsonNode body, int difficulty) throws Exception {
        assertEquals(3, body.size());
        var proof = body.get("pow");
        assertTrue(proof.get("t").isIntegralNumber());
        assertTrue(proof.get("d").isIntegralNumber());
        assertEquals(difficulty, proof.get("d").intValue());
        assertTrue(proof.get("n").textValue().matches("[0-9]{1,20}"));
        String input = body.get("address").textValue() + proof.get("t").longValue() + proof.get("n").textValue();
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        for (int bit = 0; bit < difficulty; bit++) {
            assertEquals(0, digest[bit / 8] & (0x80 >> (bit % 8)));
        }
    }

    @Test
    void guestQuickSolvesFreshProofAndReadsWithSeparateMailboxToken() throws Exception {
        reply(200, DOMAINS);
        reply(200, challenge(16));
        replyMailbox();
        long start = Instant.now().getEpochSecond();
        var guest = MailTd.guest(base);
        var mailbox = guest.quick();
        received("GET", "/system-domains", null);
        var first = received("POST", "/accounts", null);
        var second = received("POST", "/accounts", null);
        assertTrue(second.receivedAt() - first.receivedAt() >= Duration.ofSeconds(1).toNanos());
        var initial = first.json();
        var retry = second.json();
        checkProof(initial, 15);
        checkProof(retry, 16);
        assertFalse(initial.get("pow").has("token"));
        assertEquals("step-16", retry.at("/pow/token").textValue());
        assertTrue(initial.at("/pow/t").longValue() >= start);
        assertTrue(retry.at("/pow/t").longValue() > initial.at("/pow/t").longValue());
        assertTrue(retry.at("/pow/t").longValue() <= Instant.now().getEpochSecond());
        assertEquals("a", mailbox.id());
        assertEquals("mailbox-token", mailbox.token());
        assertTrue(mailbox.address().matches("[0-9a-f]{20}@mx\\.test"));
        assertTrue(mailbox.password().matches("(?=.*[a-z])(?=.*[A-Z])(?=.*[0-9])[a-zA-Z0-9]{6}"));
        for (var body : List.of(initial, retry)) {
            assertEquals(mailbox.address(), body.get("address").textValue());
            assertEquals(mailbox.password(), body.get("password").textValue());
        }
        assertFalse(mailbox.toString().contains(mailbox.password()));
        assertFalse(mailbox.toString().contains(mailbox.token()));

        reply(200, "{\"page\":1,\"messages\":[]}");
        var reader = MailTd.builder(mailbox.token()).baseUrl(base).build();
        reader.mailboxes().listMessages(mailbox.id(), 1);
        received("GET", "/accounts/a/messages?page=1", "Bearer mailbox-token");
        reply(200, DOMAINS);
        guest.mailboxes().listAvailableDomains();
        received("GET", "/system-domains", null);
    }

    @Test
    void authenticatedQuickUsesFirstSystemDomainAndNeverDowngrades() throws Exception {
        reply(200, """
                {"domains":[{"domain":"own.test","custom":true,"default":true},
                            {"domain":"first.test"},{"domain":"second.test"}]}
                """);
        replyMailbox();
        var mailbox = client.quick();
        received("GET", "/system-domains");
        var body = received("POST", "/accounts").json();
        assertEquals(2, body.size());
        assertTrue(mailbox.address().endsWith("@first.test"));
        assertEquals(mailbox.address(), body.get("address").textValue());
        assertEquals(mailbox.password(), body.get("password").textValue());

        reply(200, DOMAINS);
        reply(200, challenge(16));
        assertThrows(IOException.class, client::quick);
        received("GET", "/system-domains");
        assertFalse(received("POST", "/accounts").json().has("pow"));
        assertTrue(requests.isEmpty());
    }

    @Test
    void unrecognizedCredentialCannotTriggerGuestProof() throws Exception {
        reply(200, DOMAINS);
        reply(400, "{\"error\":\"proof of work required\"}");
        var unknown = MailTd.builder("unknown").baseUrl(base).build();
        assertEquals(400, assertThrows(ApiException.class, unknown::quick).status());
        received("GET", "/system-domains", "Bearer unknown");
        assertFalse(received("POST", "/accounts", "Bearer unknown").json().has("pow"));
        assertTrue(requests.isEmpty());
    }

    @Test
    void interruptedQuickSendsNoRequest() {
        var guest = MailTd.guest(base);
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedException.class, guest::quick);
            assertTrue(requests.isEmpty());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void guestQuickRejectsAmbiguousOrInvalidResponsesWithoutReposting() throws Exception {
        var guest = MailTd.guest(base);
        for (String response : List.of(challenge(15), challenge(24),
                "{\"status\":\"retry\",\"required_difficulty\":16,\"token\":\" \"}",
                "{\"status\":\"retry\",\"required_difficulty\":16.5,\"token\":\"step\"}",
                "{\"status\":\"retry\",\"required_difficulty\":16,\"token\":\"step\",\"id\":\"a\"}",
                "{\"status\":\"retry\",\"required_difficulty\":16,\"token\":\"step\",\"address\":\"a@test\"}",
                "{\"id\":\"a\",\"address\":\"a@test\",\"token\":\"\"}",
                "{\"id\":\"a\",\"address\":\"wrong@test\",\"token\":\"mailbox-token\"}",
                "{\"id\":\"a\",\"token\":\"step\"}")) {
            reply(200, DOMAINS);
            reply(200, response);
            assertThrows(IOException.class, guest::quick);
            received("GET", "/system-domains", null);
            received("POST", "/accounts", null);
            assertTrue(requests.isEmpty());
        }
    }

    @Test
    void guestQuickStopsAfterThreeStepUps() throws Exception {
        reply(200, DOMAINS);
        for (int d = 16; d <= 19; d++) reply(200, challenge(d));
        assertThrows(IOException.class, MailTd.guest(base)::quick);
        received("GET", "/system-domains", null);
        for (int d = 15; d <= 18; d++) {
            var body = received("POST", "/accounts", null).json();
            checkProof(body, d);
            if (d > 15) assertEquals("step-" + d, body.at("/pow/token").textValue());
        }
        assertTrue(requests.isEmpty());
    }

    @Test
    void quickDoesNotRetryHttpFailuresOrUseRestrictedGuestDomains() throws Exception {
        var guest = MailTd.guest(base);
        reply(429, "{}");
        assertEquals(429, assertThrows(ApiException.class, guest::quick).status());
        received("GET", "/system-domains", null);
        reply(200, "{\"domains\":[{\"domain\":\"pro.test\",\"pro_only\":true,\"default\":true}]}");
        assertThrows(IOException.class, guest::quick);
        received("GET", "/system-domains", null);
        reply(200, DOMAINS);
        reply(429, challenge(16));
        assertEquals(429, assertThrows(ApiException.class, guest::quick).status());
        received("GET", "/system-domains", null);
        received("POST", "/accounts", null);
        assertTrue(requests.isEmpty());
    }

    @Test
    void missingOrInvalidTokensNeverSelectGuestMode() {
        for (String token : new String[]{null, "", " ", "Bearer td_test", "td_test\n"}) {
            assertThrows(IllegalArgumentException.class, () -> new MailTd(token));
            assertThrows(IllegalArgumentException.class, () -> MailTd.builder(token));
        }
    }

    @Test
    void returnsSystemAndVerifiedPersonalDomainsWithoutMixingWorkspaces() throws Exception {
        reply(200, """
                {"domains":[{"domain":"mx.example.test","default":true}]}
                """);
        reply(200, """
                {"status":"active","downgraded":false}
                """);
        reply(200, """
                {"domains":[
                  {"domain":"MX.example.test","verify_status":"verified"},
                  {"domain":"pending.test","verify_status":"pending"},
                  {"domain":"mine.test","verify_status":"verified","verify_token":"private"}]}
                """);
        var domains = client.mailboxes().listAvailableDomains();
        assertEquals(List.of("mx.example.test", "mine.test"), domains.stream().map(Mailboxes.Domain::domain).toList());
        assertTrue(domains.get(0).isDefault());
        assertTrue(domains.get(1).custom());
        assertFalse(domains.toString().contains("private"));
        received("GET", "/system-domains");
        received("GET", "/user/me");
        received("GET", "/user/domains");
    }

    @Test
    void downgradedUsersDoNotFetchCustomDomains() throws Exception {
        reply(200, "{\"domains\":[]}");
        reply(200, "{\"status\":\"active\",\"downgraded\":true}");
        assertTrue(client.mailboxes().listAvailableDomains().isEmpty());
        assertEquals(2, requests.size());
    }

    @Test
    void createsThenReadsMailboxWithoutPrintingTheMailboxToken() throws Exception {
        reply(201, """
                {"id":"a","address":"qa-1@example.test","token":"secret"}
                """);
        reply(200, """
                {"page":1,"messages":[{"id":"m","is_read":false,"preview_text":"hello"}]}
                """);
        reply(200, """
                {"id":"m","text_body":"hello","attachments":[{"index":0,"content_type":"image/png"}]}
                """);
        var boxes = client.mailboxes();
        var account = boxes.create("qa-1@example.test", "test-password");
        assertEquals("secret", account.token());
        assertFalse(account.toString().contains(account.token()));
        assertEquals("test-password", received("POST", "/accounts").json().get("password").asText());

        var first = boxes.waitForEmail(account.id(), Duration.ofSeconds(2)).orElseThrow();
        assertFalse(first.isRead());
        received("GET", "/accounts/a/messages?page=1");
        var mail = boxes.getMessage(account.id(), first.id());
        assertEquals("hello", mail.textBody());
        assertEquals("image/png", mail.attachments().get(0).contentType());
        received("GET", "/accounts/a/messages/m");
    }

    @Test
    void reopensMailboxWithoutReplacingClientCredentials() throws Exception {
        String session = """
                {"id":"a","address":"qa-1@example.test","token":"mailbox-token"}
                """;
        reply(200, session);
        reply(200, session);
        var boxes = client.mailboxes();
        var login = boxes.exchangeToken("qa-1@example.test", "test-password");
        var body = received("POST", "/token").json();
        assertEquals(login.address(), body.get("address").asText());
        assertEquals("test-password", body.get("password").asText());
        assertEquals(login.id(), boxes.switchHistoryMailbox(login.id()).id());
        assertEquals(0, received("POST", "/history/mailboxes/a/switch").body().length);

        reply(200, """
                {"id":"a","address":"qa-1@example.test"}
                """);
        assertThrows(IOException.class, () -> boxes.switchHistoryMailbox("a"));
        received("POST", "/history/mailboxes/a/switch");
    }

    @Test
    void reportsApiReasonAndRequestIdWhenMessageIsAbsent() {
        reply(400, """
                {"error":"local_part too long (max 20)"}
                """);
        var error = assertThrows(ApiException.class, () ->
                client.mailboxes().create("qa-123456789012345678@example.test", "test-password"));
        assertTrue(error.getMessage().contains("local_part too long (max 20)"));
        assertTrue(error.getMessage().contains("req-1"));
        assertFalse(error.getMessage().contains("test-password"));
        received("POST", "/accounts");
    }

    @Test
    void keepsBinaryBodiesIntactAndDoesNotInventAnIdForDroppedMail() throws Exception {
        byte[] raw = {0, 13, 10, (byte) 0xff};
        reply(200, "{\"dropped\":true}");
        var ca = client.catchAll();
        var result = ca.injectRawEmail("qa.test", "test+1", raw);
        assertTrue(result.dropped());
        assertNull(result.id());
        Request inject = received("POST", "/domains/qa.test/inboxes/test%2B1");
        assertArrayEquals(raw, inject.body());
        assertEquals("message/rfc822", inject.contentType());

        responses.add(request -> new Response(200, "application/octet-stream", raw));
        assertArrayEquals(raw, ca.message("qa.test", "m").downloadAttachment("0"));
        received("GET", "/domains/qa.test/messages/m/attachments/0");
        assertThrows(IllegalArgumentException.class, () -> ca.injectRawEmail("private", "*", raw));
        assertThrows(IllegalArgumentException.class, () -> ca.message("qa.test", ".."));
        assertTrue(requests.isEmpty());
    }

    @Test
    void handlesPrivateInboxPollingAndEncodedCursors() throws Exception {
        reply(200, """
                {"domains":[{"domain":"t.test","is_hosted_subdomain":true,"status":"active"}]}
                """);
        reply(200, "{\"msgs\":[]}");
        reply(200, """
                {"msgs":[{"id":"x","raw_size":12}],"next_cursor":"next"}
                """);
        var ca = client.catchAll();
        String domain = ca.listDomains().activeHostedDomain().orElseThrow().domain();
        assertTrue(ca.waitForEmail(domain, "qa", 30).isEmpty());
        var page = ca.listMessages(domain, "*", Map.of("cursor", "a+b/="));
        assertEquals("next", page.nextCursor());
        assertEquals(12, page.messages().get(0).rawSize());
        received("GET", "/domains");
        assertTrue(requests.remove().path().contains("wait=30s"));
        received("GET", "/domains/t.test/inboxes/*?cursor=a%2Bb%2F%3D");
    }

    @Test
    void malformedResponsesAreNotEmptyMailboxes() {
        reply(200, "{}");
        assertThrows(IOException.class, () -> client.mailboxes().listMessages("a", 1));
        reply(200, "null");
        assertThrows(IOException.class, () -> client.catchAll().waitForEmail("private", "qa", 1));
    }

    @Test
    void retriesTransientReadsButNeverWritesOrReadsThatDelete() throws Exception {
        reply(429, "{}");
        reply(503, "{}");
        reply(200, "{\"domains\":[]}");
        assertTrue(client.mailboxes().listSystemDomains().isEmpty());
        assertEquals(3, requests.size());
        reply(503, "{\"error\":\"unavailable\",\"message\":\"Try later\"}");
        ApiException error = assertThrows(ApiException.class, () -> client.mailboxes().create("qa@test", "secret"));
        assertEquals(503, error.status());
        assertEquals("unavailable", error.code());
        assertEquals("req-1", error.requestId());
        reply(429, "{}");
        assertThrows(ApiException.class, () -> client.catchAll().message("private", "m").readAndDelete("0s"));
        assertEquals(5, requests.size());
    }

    @Test
    void keepsRedirectsAndNonJsonErrorsOutOfTheSuccessPath() {
        reply(302, "<html>Redirect</html>");
        var error = assertThrows(ApiException.class, () -> client.mailboxes().me());
        assertEquals(302, error.status());
        assertEquals("http_302", error.code());
        assertEquals(1, requests.size());
    }

    @Test
    void usesExplicitSessionAndWorkspaceParameters() throws Exception {
        reply(200, "{}");
        client.catchAll().stopLoadTest("qa.test", "session-1");
        received("POST", "/domains/qa.test/load-test/stop?session_id=session-1");
        reply(200, "{}");
        client.workspace().updateMemberRole("member", Workspace.Role.VIEWER);
        assertEquals("viewer", received("PATCH", "/team/members/member").json().get("role").asText());
        reply(201, "{}");
        client.tokens().createScoped("ci", Tokens.Scope.READ);
        JsonNode body = received("POST", "/tokens").json();
        assertEquals("read", body.get("scope").asText());
        assertEquals("catchall_scoped", body.get("access_mode").asText());
        reply(204, "");
        client.webhooks().delete("w");
        received("DELETE", "/webhooks/w");
        reply(200, "{}");
        client.catchAll().rules("qa.test").enable("r");
        received("POST", "/domains/qa.test/rules/r/enable");
    }

    @Test
    void onlyMessageEventsAreDeliveredAsMail() throws Exception {
        String events = ": ping\r\n\r\nevent: message\r\ndata: {\"id\":\"m\",\r\ndata: \"local_part\":\"qa\"}\r\n\r\n"
                + "event: error\ndata: {\"error\":\"slow_consumer\"}\n\n";
        responses.add(request -> new Response(200, "text/event-stream; charset=utf-8", events.getBytes(StandardCharsets.UTF_8)));
        try (var stream = client.catchAll().streamMessages("private", "qa")) {
            assertEquals("qa", stream.next().localPart());
            assertEquals("slow_consumer", assertThrows(ApiException.class, stream::next).code());
        }
        received("GET", "/domains/private/stream/qa");
    }

    @Test
    void rejectsOversizedStreamFrames() throws Exception {
        String data = "data: " + "a".repeat(65537);
        responses.add(request -> new Response(200, "text/event-stream", data.getBytes(StandardCharsets.UTF_8)));
        try (var stream = client.catchAll().streamMessages("private", "*")) {
            assertThrows(IOException.class, stream::next);
        }
    }
}
