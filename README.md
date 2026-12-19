<p align="center">
  <a href="https://mail.td">
    <img src="https://mail.td/logo-readme.svg" width="180" alt="Mail.td">
  </a>
</p>

<p align="center">
  <a href="https://central.sonatype.com/artifact/io.github.mailtd/mailtd-java"><img src="https://img.shields.io/maven-central/v/io.github.mailtd/mailtd-java" alt="Maven Central Version"></a>
  <img src="https://img.shields.io/badge/Java-17%2B-007396" alt="Java 17+">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-4C9A2A" alt="MIT License"></a>
</p>

# Mail.td Java SDK

Receive email in a password-protected mailbox or give each integration test its own private inbox.
Version 3 uses the JDK HTTP client and Jackson to access the [Mail.td HTTP API v2](https://mail.td/api/v2/docs).

[Installation](#installation) · [Quick mailboxes](#quick-mailboxes) · [Private inboxes](#private-inboxes) · [Personal mailboxes](#personal-mailboxes) · [Live messages](#live-messages) · [Errors](#errors-and-retries)

## Installation

Requires JDK 17 or later. Add the Maven Central dependency to your `pom.xml`:

```xml
<dependency>
  <groupId>io.github.mailtd</groupId>
  <artifactId>mailtd-java</artifactId>
  <version>3.1.0</version>
</dependency>
```

Or with Gradle:

```kotlin
implementation("io.github.mailtd:mailtd-java:3.1.0")
```

## Quick mailboxes

The generated password is six characters long and includes uppercase letters, lowercase letters and digits.

`quick()` generates a random address and password on the default system domain, or the first
available system domain. A guest client solves proof of work automatically. The examples use
the live API by default.

```java
import io.github.mailtd.MailTd;

public class QuickMailboxApp {
    public static void main(String[] args) throws Exception {
        var mailbox = MailTd.guest().quick();
        System.out.println(mailbox.address());
        var reader = new MailTd(mailbox.token());
        var page = reader.mailboxes().listMessages(mailbox.id(), 1);
        System.out.println(page.messages().size());
    }
}
```

Keep `mailbox.token()` and `mailbox.password()` secret. Save the address and password securely
to reopen the mailbox later. The original client keeps its credentials.

To create the mailbox with a personal [API token](https://mail.td/pro/tokens), replace the
creation line with the following. The client uses the supplied token and never falls back to
guest proof of work.

```java
var mailbox = new MailTd(System.getenv("MAILTD_TOKEN")).quick();
```

For a local server, use `MailTd.guest("http://127.0.0.1:8080")` or
`MailTd.builder(token).baseUrl("http://127.0.0.1:8080").build()`. Use the same base URL
when building the reader with `mailbox.token()`. The SDK appends `/api/v2` if needed.

### Token setup

For the authenticated examples below, create a personal token with `personal_full` access.
In Bash, enter the token without saving it in shell history.

```bash
read -r -s -p "Mail.td API token: " MAILTD_TOKEN
echo
export MAILTD_TOKEN
```

## Private inboxes

Mail.td is receive-only. HTTP injection delivers a test message directly to your private inbox.
Give each test its own address on your hosted domain. A workspace token with write access also works here.

Save this example as `src/main/java/InvoiceTestApp.java` and run `mvn compile`.
Run its `main` method in your IDE with `MAILTD_TOKEN` set in the run configuration.
The example checks the subject of the stored message by ID after your routing rules run.

```java
import io.github.mailtd.MailTd;
import java.util.Map;
import java.util.UUID;

public class InvoiceTestApp {
    public static void main(String[] args) throws Exception {
        var client = new MailTd(System.getenv("MAILTD_TOKEN"));
        var inboxes = client.catchAll();
        var hosted = inboxes.listDomains().activeHostedDomain()
                .orElseThrow(() -> new IllegalStateException("No active hosted domain"));

        String inbox = "invoice-" + UUID.randomUUID();
        var result = inboxes.injectEmail(hosted.domain(), inbox, Map.of(
                "from", "billing@example.com",
                "subject", "Monthly invoice #1042",
                "text", "Your invoice is ready."));
        if (result.dropped()) {
            throw new IllegalStateException("A routing rule dropped the test message");
        }

        var message = inboxes.message(hosted.domain(), result.id()).get();
        if (!"Monthly invoice #1042".equals(message.subject())) {
            throw new AssertionError("Unexpected invoice subject");
        }
        System.out.println(message.subject());
    }
}
```

On success, the program prints `Monthly invoice #1042`.

To test SMTP delivery, have your application send email to `inbox + "@" + hosted.domain()` instead of
injecting it. Call `inboxes.waitForEmail(hosted.domain(), inbox, 30)` for one server-side wait.
Existing messages return immediately. An empty `Optional` means the server returned an empty inbox.

## Personal mailboxes

Choose a new password for this mailbox. Keep it separate from your API token.

```bash
read -r -s -p "New mailbox password: " MAILTD_MAILBOX_PASSWORD
echo
export MAILTD_MAILBOX_PASSWORD
```

Save the following class as `src/main/java/MailboxApp.java` and run its `main` method.
Each run creates a mailbox that remains available after the program exits.
Send an email with the subject `Hello Mail.td` to the printed address within 60 seconds.
The program prints the subject of the first message it receives.

```java
import io.github.mailtd.MailTd;
import java.time.Duration;
import java.util.UUID;

public class MailboxApp {
    public static void main(String[] args) throws Exception {
        var client = new MailTd(System.getenv("MAILTD_TOKEN"));
        var boxes = client.mailboxes();
        String password = System.getenv("MAILTD_MAILBOX_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("Set MAILTD_MAILBOX_PASSWORD");
        }

        var domain = boxes.listAvailableDomains().stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("No available mailbox domain"));
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String address = "qa-" + suffix + "@" + domain.domain();
        var account = boxes.create(address, password);
        System.out.println("Send a test email to " + account.address());

        var first = boxes.waitForEmail(account.id(), Duration.ofSeconds(60));
        if (first.isEmpty()) {
            System.out.println("No message arrived. Check mailbox " + account.id() + " later.");
            return;
        }
        var message = boxes.getMessage(account.id(), first.get().id());
        System.out.println(message.subject());
    }
}
```

`listAvailableDomains()` includes eligible system domains and your own verified custom domains.
`waitForEmail` on a personal mailbox polls page one every two seconds. It can return an existing message.
Use `getSource` and `downloadAttachment` for the original bytes.

To reopen a mailbox, call `boxes.exchangeToken(address, password)` with its address and password.
For a mailbox in your personal history, use `boxes.switchHistoryMailbox(account.id())`.
Both return a mailbox token and leave the current client unchanged. Use a separate client
for the mailbox token and keep it out of logs.

## Live messages

Reuse the same `MailTd` client across requests. A stream has one reader. Use try-with-resources
to release the connection and close it from another thread to cancel a blocked read.

```java
try (var stream = client.catchAll().streamMessages("private", "qa")) {
    var event = stream.next();
    System.out.println(event.id());
}
```

`"private"` selects all active workspace domains. Use an exact domain to narrow the subscription.
Only message events produce a result. An interrupted stream raises `IOException`.
A server drain raises `ApiException` with code `reconnect` and a `retry_ms` hint in `details()`.
The SDK does not reopen streams automatically. On reconnect, check the inbox for missed messages
and deduplicate by message ID. Quota and permission errors require caller action.

## API guide

| Entry point | Operations |
| --- | --- |
| `client.quick()` | Create a random mailbox and return its ID, address, token and password |
| `client.mailboxes()` | Manage accounts and custom domains, read email, download attachments and mark messages as read |
| `client.catchAll()` | Manage testing domains, list or inject messages, subscribe to SSE and run SMTP load tests |
| `client.catchAll().message(domain, id)` | Read headers, links, text, HTML, SMTP logs, attachments or the original email |
| `client.catchAll().rules(domain)` | Manage rules and inspect deliveries |
| `client.webhooks()` | Configure outgoing webhooks and inbound endpoints, rotate secrets and test delivery |
| `client.workspace()` | Manage team members and read usage and plan information |
| `client.tokens()` | Create personal or scoped tokens, inspect access and revoke credentials |

Mailbox and inbox reads return Java records. Configuration operations return Jackson `JsonNode` values
using the field names in the [API reference](https://mail.td/api/v2/docs).
Never log complete responses containing tokens, email contents or signing secrets.

For pagination, pass `Map.of("limit", 25)` to `listMessages(domain, inbox, query)`. Read `page.messages()`
and pass `page.nextCursor()` as `cursor` on the next call until it is absent or empty.
Do not combine `cursor` with `skip`. Load tests count messages and discard their contents.
Pass the returned `session_id` to `stopLoadTest` so a delayed stop cannot end a new session.

## Errors and retries

`ApiException` extends `IOException`. Check `status()`, `code()`, `requestId()` and `headers()`
before deciding what to do. A terminal SSE event can have HTTP status 200 because the stream
was already open. Connection and parsing failures propagate as `IOException`.
Blocking HTTP operations also propagate `InterruptedException`.

By default, the client retries read-only GET requests up to three times on HTTP 429 or 503.
It honors `Retry-After` or `RateLimit-Reset` and returns the error immediately for delays over 30 seconds.
Without a hint the delays start at 500 ms and double. These retries exclude writes,
reads with `delete`, mailbox polling, SSE connections and all requests made by `quick()`.

Guest creation accepts up to three explicit proof-of-work challenges. It waits at least
one second before solving each new challenge. HTTP and network errors propagate immediately.
`quick()` runs on the calling thread. In an asynchronous application, use a worker thread
and interrupt it to cancel the operation.

```java
var client = MailTd.builder(System.getenv("MAILTD_TOKEN"))
        .timeout(java.time.Duration.ofSeconds(15))
        .maxRetries(0)
        .build();
```

The default timeout is 30 seconds per HTTP attempt. A private long poll allows at least
the requested wait plus 10 seconds for transport. The SSE timeout covers connection setup.

### Troubleshooting

| Symptom | What to check |
| --- | --- |
| HTTP 400 on mailbox creation | Use 1–20 characters before `@`. Use lowercase ASCII letters, digits, dots, underscores or hyphens. Start and end with a letter or digit. |
| HTTP 401 or 403 | Check which token the client uses. A scoped workspace token only covers its workspace. |
| HTTP 429 on creation | Space creation attempts at least one second apart, including failed attempts. Respect the server's retry delay. |
| No message arrived | Check the recipient address and read the same mailbox again. Running the entire example creates a different address. |

## Development

Run `mvn clean verify`. Tests use an in-process HTTP server on the loopback interface.
They require no Mail.td credentials and send no email.

## License

[MIT](LICENSE)
