package io.github.mailtd;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
                           String contentType, byte[] body) {
        JsonNode json() throws IOException {
            return Transport.JSON.readTree(body);
        }
    }

    private record Response(int status, String contentType, byte[] body) {}

    private final Queue<Request> requests = new ConcurrentLinkedQueue<>();
    private final Queue<Response> responses = new ConcurrentLinkedQueue<>();
    private HttpServer server;
    private String base;
    private MailTd client;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                        headers.getFirst("Authorization"), headers.getFirst("User-Agent"),
                        headers.getFirst("Content-Type"), exchange.getRequestBody().readAllBytes()));
                Response response = responses.poll();
                if (response == null) {
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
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
        responses.add(new Response(status, "application/json", json.getBytes(StandardCharsets.UTF_8)));
    }

    private Request received(String method, String path) {
        Request request = requests.remove();
        assertEquals(method, request.method());
        assertEquals("/gateway/api/v2" + path, request.path());
        assertEquals("Bearer td_test", request.auth());
        assertEquals(MailTd.USER_AGENT, request.userAgent());
        return request;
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

        responses.add(new Response(200, "application/octet-stream", raw));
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
        responses.add(new Response(200, "text/event-stream; charset=utf-8", events.getBytes(StandardCharsets.UTF_8)));
        try (var stream = client.catchAll().streamMessages("private", "qa")) {
            assertEquals("qa", stream.next().localPart());
            assertEquals("slow_consumer", assertThrows(ApiException.class, stream::next).code());
        }
        received("GET", "/domains/private/stream/qa");
    }

    @Test
    void rejectsOversizedStreamFrames() throws Exception {
        String data = "data: " + "a".repeat(65537);
        responses.add(new Response(200, "text/event-stream", data.getBytes(StandardCharsets.UTF_8)));
        try (var stream = client.catchAll().streamMessages("private", "*")) {
            assertThrows(IOException.class, stream::next);
        }
    }
}
