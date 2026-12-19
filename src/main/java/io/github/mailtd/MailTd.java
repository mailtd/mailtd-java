package io.github.mailtd;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Objects;

/**
 * Thread-safe entry point for Mail.td API v2. Reuse a client across requests.
 * Create separate clients for different credentials.
 */
public final class MailTd {
    public static final String API_URL = "https://api.mail.td/api/v2";
    public static final String USER_AGENT = "mailtd-java/" +
            Objects.requireNonNullElse(MailTd.class.getPackage().getImplementationVersion(), "dev");

    private final Mailboxes mailboxes;
    private final CatchAll catchAll;
    private final Webhooks webhooks;
    private final Tokens tokens;
    private final Workspace workspace;

    public MailTd(String token) {
        this(builder(token));
    }

    /** Create a client without an Authorization header. */
    public static MailTd guest() { return new Builder().build(); }

    /** Create a guest client using the same URL rules as {@link Builder#baseUrl(String)}. */
    public static MailTd guest(String baseUrl) { return new Builder().baseUrl(baseUrl).build(); }

    private MailTd(Builder builder) {
        Transport api = new Transport(builder.baseUrl, builder.token, builder.timeout, builder.maxRetries);
        mailboxes = new Mailboxes(api);
        catchAll = new CatchAll(api);
        webhooks = new Webhooks(api);
        tokens = new Tokens(api);
        workspace = new Workspace(api);
    }

    /** Create a random system mailbox. Guest clients solve proof of work on the calling thread. */
    public QuickMailbox quick() throws IOException, InterruptedException {
        return mailboxes.quick();
    }

    /** Keep the mailbox token and generated password private. */
    public record QuickMailbox(String id, String address, String token, String password) {
        @Override public String toString() { return "QuickMailbox[id=" + id + "]"; }
    }

    public Mailboxes mailboxes() { return mailboxes; }
    public CatchAll catchAll() { return catchAll; }
    public Webhooks webhooks() { return webhooks; }
    public Tokens tokens() { return tokens; }
    public Workspace workspace() { return workspace; }

    public static Builder builder(String token) { return new Builder(token); }

    static boolean validToken(String token) {
        return token != null && !token.isBlank() && token.chars().noneMatch(Character::isWhitespace);
    }

    public static final class Builder {
        private final String token;
        private URI baseUrl = URI.create(API_URL);
        private Duration timeout = Duration.ofSeconds(30);
        private int maxRetries = 3;

        private Builder() { token = null; }

        private Builder(String token) {
            if (!validToken(token)) {
                throw new IllegalArgumentException("Expected a nonempty token without the Bearer prefix");
            }
            this.token = token;
        }

        /** Accepts an origin, a gateway prefix, or the full API v2 URL. */
        public Builder baseUrl(String url) {
            URI uri = URI.create(url.strip());
            boolean http = "https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme());
            if (!http || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getQuery() != null || uri.getFragment() != null) {
                throw new IllegalArgumentException("A base URL cannot contain credentials, a query or a fragment");
            }
            String base = uri.toString().replaceFirst("/+$", "").replaceFirst("(/api/v2)+$", "/api/v2");
            if (!base.endsWith("/api/v2")) {
                base += base.endsWith("/api") ? "/v2" : "/api/v2";
            }
            this.baseUrl = URI.create(base);
            return this;
        }

        public Builder timeout(Duration timeout) {
            if (timeout.toMillis() < 1) throw new IllegalArgumentException("Timeout must be at least 1 ms");
            this.timeout = timeout;
            return this;
        }

        /** Additional attempts on read-only 429/503 responses. Zero disables retries. */
        public Builder maxRetries(int count) {
            if (count < 0 || count > 10) throw new IllegalArgumentException("Expected 0 to 10 retries");
            maxRetries = count;
            return this;
        }

        public MailTd build() { return new MailTd(this); }
    }
}
