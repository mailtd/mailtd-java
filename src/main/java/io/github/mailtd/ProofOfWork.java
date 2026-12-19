package io.github.mailtd;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.DigestException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;

final class ProofOfWork {
    private static final int INITIAL_DIFFICULTY = 15;
    private static final int MAX_DIFFICULTY = 23;
    private static final int MAX_STEP_UPS = 3;
    private static final int MAX_TOKEN_BYTES = 512;

    private ProofOfWork() {}

    static JsonNode create(Transport api, String address, String password) throws IOException, InterruptedException {
        int difficulty = INITIAL_DIFFICULTY;
        String token = null;
        var challenges = new HashSet<String>();
        while (true) {
            long timestamp = Instant.now().getEpochSecond();
            String nonce = solve(address + timestamp, difficulty);
            var proof = Transport.JSON.createObjectNode().put("t", timestamp).put("n", nonce).put("d", difficulty);
            if (token != null) proof.put("token", token);
            var body = Map.of("address", address, "password", password, "pow", proof);
            var response = api.writeResponse("POST", "/accounts", Map.of(), body);
            JsonNode result = Transport.decode(response);
            token = result.path("token").textValue();
            if (challenges.contains(token)) throw new IOException("Reused mailbox challenge token");
            if (!"retry".equals(result.path("status").textValue())) return result;

            JsonNode required = result.path("required_difficulty");
            if (response.statusCode() != 200 || result.has("id") || result.has("address")
                    || !required.isIntegralNumber() || !required.canConvertToInt()
                    || required.intValue() <= difficulty || required.intValue() > MAX_DIFFICULTY
                    || !MailTd.validToken(token) || token.getBytes(StandardCharsets.UTF_8).length > MAX_TOKEN_BYTES) {
                throw new IOException("Invalid mailbox proof challenge");
            }
            if (challenges.size() >= MAX_STEP_UPS) throw new IOException("Mailbox proof challenge limit reached");
            challenges.add(token);
            difficulty = required.intValue();
            // The challenge counts against the one-second account creation window.
            Thread.sleep(1000);
        }
    }

    private static String solve(String prefix, int difficulty) throws IOException, InterruptedException {
        byte[] input = prefix.getBytes(StandardCharsets.UTF_8);
        byte[] digits = new byte[20];
        byte[] hash = new byte[32];
        ByteBuffer words = ByteBuffer.wrap(hash);
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            for (long nonce = 0; ; nonce++) {
                if ((nonce & 1023) == 0 && Thread.interrupted()) throw new InterruptedException();
                // Reuse the decimal and digest buffers across millions of candidates.
                int start = digits.length;
                long value = nonce;
                do {
                    digits[--start] = (byte) ('0' + value % 10);
                    value /= 10;
                } while (value != 0);
                sha256.update(input);
                sha256.update(digits, start, digits.length - start);
                sha256.digest(hash, 0, hash.length);
                if (Integer.numberOfLeadingZeros(words.getInt(0)) >= difficulty) return Long.toString(nonce);
            }
        } catch (NoSuchAlgorithmException | DigestException e) {
            throw new IOException("Could not compute SHA-256 mailbox proof", e);
        }
    }
}
