package io.github.mailtd;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static io.github.mailtd.Transport.JSON;
import static io.github.mailtd.Transport.segment;

/** Password-protected personal mailboxes. Use a personal token for account management. */
public final class Mailboxes {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Transport api;

    Mailboxes(Transport api) {
        this.api = api;
    }

    public record Domain(String id, String domain, @JsonProperty("default") boolean isDefault,
                         boolean proOnly, int sortOrder, boolean custom) {}

    public record Account(String id, String address, String token, String role,
                          Long quota, Long used, String createdAt) {
        public Account {
            if (id == null || id.isBlank()) throw new IllegalArgumentException("Missing account ID");
        }

        @Override public String toString() { return "Account[id=" + id + "]"; }
    }

    public record Attachment(int index, String filename, long size, String contentType, String contentId) {}

    /** Body fields are populated only for message detail requests. */
    public record Message(String id, String sender, String from, String subject, String address,
                          long size, String createdAt, String previewText, Boolean isRead,
                          String textBody, String htmlBody, List<Attachment> attachments, JsonNode authResults) {}

    public record Page(int page, List<Message> messages) {
        public Page { messages = List.copyOf(messages); }
    }

    private static JsonNode domainArray(JsonNode response) throws IOException {
        JsonNode items = response.path("domains");
        if (!items.isArray()) throw new IOException("Expected an array of mailbox domains");
        return items;
    }

    public List<Domain> listSystemDomains() throws IOException, InterruptedException {
        return listSystemDomains(true);
    }

    private List<Domain> listSystemDomains(boolean retry) throws IOException, InterruptedException {
        var response = api.get("/system-domains", Map.of(), api.timeout, retry);
        var rows = JSON.treeToValue(domainArray(response), Domain[].class);
        for (Domain row : rows) {
            if (row == null || row.domain() == null || row.domain().isBlank()) {
                throw new IOException("Missing system domain");
            }
        }
        return List.of(rows);
    }

    /** Adds only verified personal domains. Workspace domains and DNS secrets are excluded. */
    public List<Domain> listAvailableDomains() throws IOException, InterruptedException {
        List<Domain> system = listSystemDomains();
        if (!api.hasPersonalCredential()) return system;
        JsonNode user = me();
        if (!"active".equals(user.path("status").asText()) || !user.path("downgraded").isBoolean()
                || user.get("downgraded").booleanValue()) return system;

        var domains = new LinkedHashMap<String, Domain>();
        for (var row : system) domains.put(row.domain().toLowerCase(Locale.ROOT), row);
        for (var row : domainArray(listCustomDomains())) {
            if (!"verified".equals(row.path("verify_status").asText())) continue;
            String name = row.path("domain").asText("");
            if (name.isBlank()) throw new IOException("Missing custom domain");
            domains.putIfAbsent(name.toLowerCase(Locale.ROOT),
                    new Domain(row.path("id").asText(null), name, false, false, 0, true));
        }
        return List.copyOf(domains.values());
    }

    MailTd.QuickMailbox quick() throws IOException, InterruptedException {
        Domain selected = null;
        for (Domain domain : listSystemDomains(false)) {
            if (domain.custom() || (api.isGuest() && domain.proOnly())) continue;
            if (selected == null || domain.isDefault()) selected = domain;
            if (domain.isDefault()) break;
        }
        if (selected == null) throw new IOException("No available system domain");

        String address = randomHex(10) + "@" + selected.domain().strip().toLowerCase(Locale.ROOT);
        String password = quickPassword();
        Account account = api.isGuest()
                ? parseSession(ProofOfWork.create(api, address, password))
                : create(address, password);
        if (!address.equals(account.address())) throw new IOException("Unexpected mailbox address");
        return new MailTd.QuickMailbox(account.id(), account.address(), account.token(), password);
    }

    private static String quickPassword() {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        char[] chars = new char[6];
        while (true) {
            for (int i = 0; i < chars.length; i++) {
                chars[i] = alphabet.charAt(RANDOM.nextInt(alphabet.length()));
            }
            String password = new String(chars);
            if (password.chars().anyMatch(Character::isUpperCase)
                    && password.chars().anyMatch(Character::isLowerCase)
                    && password.chars().anyMatch(Character::isDigit)) {
                return password;
            }
        }
    }

    private static String randomHex(int bytes) {
        byte[] value = new byte[bytes];
        RANDOM.nextBytes(value);
        return HexFormat.of().formatHex(value);
    }

    public Account create(String address, String password) throws IOException, InterruptedException {
        return session("/accounts", Map.of("address", address, "password", password));
    }

    /** Request a mailbox token without replacing this client's credential. */
    public Account exchangeToken(String address, String password) throws IOException, InterruptedException {
        return session("/token", Map.of("address", address, "password", password));
    }

    /** Reopen a mailbox from the authenticated user's history. */
    public Account switchHistoryMailbox(String accountId) throws IOException, InterruptedException {
        return session("/history/mailboxes/" + segment(accountId) + "/switch", null);
    }

    private Account session(String path, Map<String, String> body) throws IOException, InterruptedException {
        return parseSession(api.write("POST", path, body));
    }

    private static Account parseSession(JsonNode body) throws IOException {
        if ("retry".equals(body.path("status").textValue())) throw new IOException("Unexpected mailbox challenge");
        String id = body.path("id").textValue();
        String address = body.path("address").textValue();
        if (id == null || id.isBlank() || address == null || address.isBlank()
                || !MailTd.validToken(body.path("token").textValue())) {
            throw new IOException("Incomplete mailbox session");
        }
        return JSON.treeToValue(body, Account.class);
    }

    public Account get(String accountId) throws IOException, InterruptedException {
        return JSON.treeToValue(api.get(account(accountId)), Account.class);
    }

    public void delete(String accountId) throws IOException, InterruptedException {
        api.write("DELETE", account(accountId), null);
    }

    public void resetPassword(String accountId, String password) throws IOException, InterruptedException {
        api.write("PUT", account(accountId) + "/reset-password", Map.of("password", password));
    }

    public Page listMessages(String accountId, int page) throws IOException, InterruptedException {
        if (page < 1) throw new IllegalArgumentException("Pages start at 1");
        return JSON.treeToValue(api.get(messages(accountId), Map.of("page", page)), Page.class);
    }

    /** Poll page one every two seconds. Only an empty inbox produces an empty result. */
    public Optional<Message> waitForEmail(String accountId, Duration timeout) throws IOException, InterruptedException {
        if (timeout.toMillis() < 1) throw new IllegalArgumentException("Expected a timeout of at least 1 ms");
        long deadline = System.nanoTime() + timeout.toNanos();
        String path = messages(accountId);
        long remaining;
        while ((remaining = deadline - System.nanoTime()) > 0) {
            Duration limit = Duration.ofNanos(remaining);
            if (limit.compareTo(api.timeout) > 0) limit = api.timeout;
            var page = JSON.treeToValue(api.get(path, Map.of("page", 1), limit, false), Page.class);
            if (!page.messages().isEmpty()) return Optional.of(page.messages().get(0));
            TimeUnit.NANOSECONDS.sleep(Math.min(deadline - System.nanoTime(), TimeUnit.SECONDS.toNanos(2)));
        }
        return Optional.empty();
    }

    public Message getMessage(String accountId, String id) throws IOException, InterruptedException {
        return JSON.treeToValue(api.get(message(accountId, id)), Message.class);
    }

    public byte[] getSource(String accountId, String id) throws IOException, InterruptedException {
        return api.bytes(message(accountId, id) + "/source", "message/rfc822, text/plain, */*");
    }

    public byte[] downloadAttachment(String accountId, String id, int index) throws IOException, InterruptedException {
        if (index < 0) throw new IllegalArgumentException("Negative attachment index");
        return api.bytes(message(accountId, id) + "/attachments/" + index, "*/*");
    }

    public void markRead(String accountId, String id) throws IOException, InterruptedException {
        api.write("PUT", message(accountId, id) + "/read", null);
    }

    public JsonNode markRead(String accountId, List<String> ids) throws IOException, InterruptedException {
        if (ids.isEmpty() || ids.size() > 200) throw new IllegalArgumentException("Provide 1 to 200 message IDs");
        return api.write("PUT", messages(accountId) + "/read", Map.of("ids", ids));
    }

    public JsonNode markAllRead(String accountId) throws IOException, InterruptedException {
        return api.write("PUT", messages(accountId) + "/read", Map.of("all", true));
    }

    public void deleteMessage(String accountId, String id) throws IOException, InterruptedException {
        api.write("DELETE", message(accountId, id), null);
    }

    public JsonNode clearMessages(String accountId) throws IOException, InterruptedException {
        return api.write("DELETE", messages(accountId), null);
    }

    public JsonNode me() throws IOException, InterruptedException {
        return api.get("/user/me");
    }

    public JsonNode listAccounts(Map<String, ?> query) throws IOException, InterruptedException {
        return api.get("/user/accounts", query);
    }

    public JsonNode history(Map<String, ?> query) throws IOException, InterruptedException {
        return api.get("/history/mailboxes", query);
    }

    public JsonNode listCustomDomains() throws IOException, InterruptedException {
        return api.get("/user/domains");
    }

    public JsonNode addCustomDomain(String domain) throws IOException, InterruptedException {
        return api.write("POST", "/user/domains", Map.of("domain", domain));
    }

    public JsonNode verifyCustomDomain(String id) throws IOException, InterruptedException {
        return api.write("POST", "/user/domains/" + segment(id) + "/verify", null);
    }

    public JsonNode deleteCustomDomain(String id) throws IOException, InterruptedException {
        return api.write("DELETE", "/user/domains/" + segment(id), null);
    }

    private static String account(String id) { return "/accounts/" + segment(id); }
    private static String messages(String id) { return account(id) + "/messages"; }
    private static String message(String account, String id) { return messages(account) + "/" + segment(id); }
}
