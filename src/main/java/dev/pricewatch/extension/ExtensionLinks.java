package dev.pricewatch.extension;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Connecting a browser's extension to this app. The app shows a seven-digit code, the person types
 * it into the extension, and the extension gets its own long random key in return.
 *
 * <p>The code lasts five minutes, works once, and is thrown away after five wrong tries, so it
 * can't be guessed. It's only held in memory: restarting the app cancels it. The key is stored as
 * a hash. A plain SHA-256 is enough because the key is 256 random bits, not a password.
 *
 * <p>The browser also needs to know it's talking to this app. Any program on this computer can wait on
 * the port first and pretend, and it would be handed the key. So:
 * <ul>
 *   <li>Before sending its key, the extension sends a random number and {@link #proofs} answers with an
 *       HMAC only a holder of the key's hash can make. The port is part of it, so a pretender on
 *       another port can't pass on the real app's answer.
 *   <li>The first digit of a code says which port the app is on, so a code is only ever sent there.
 * </ul>
 */
@Service
class ExtensionLinks {

    static final Duration CODE_LASTS = Duration.ofMinutes(5);
    static final int MAX_WRONG = 5;
    private static final int FIRST_PORT = 47810;

    record Code(String code, Instant expiresAt) {
    }

    private final JdbcClient jdbc;
    private final SecureRandom random = new SecureRandom();
    private Clock clock = Clock.systemUTC();
    private Code current;
    private int wrong;

    ExtensionLinks(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * The first digit of a code: 0 to 4 for the desktop app's usual ports, 8 for the server's 8080.
     * extension/api.js has the same table.
     */
    static Optional<Integer> portDigit(int port) {
        if (port >= FIRST_PORT && port < FIRST_PORT + 5) {
            return Optional.of(port - FIRST_PORT);
        }
        return port == 8080 ? Optional.of(8) : Optional.empty();
    }

    /** A new code. Any earlier one stops working. */
    synchronized Code newCode(int portDigit) {
        current = new Code(portDigit + "%06d".formatted(random.nextInt(1_000_000)), clock.instant().plus(CODE_LASTS));
        wrong = 0;
        return current;
    }

    /** Swap a code for a key. Empty if the code is wrong, used or too old. */
    synchronized Optional<String> connect(String code) {
        if (current == null || clock.instant().isAfter(current.expiresAt())) {
            current = null;
            return Optional.empty();
        }
        if (!MessageDigest.isEqual(current.code().getBytes(StandardCharsets.US_ASCII), code.getBytes(StandardCharsets.UTF_8))) {
            if (++wrong >= MAX_WRONG) {
                current = null;
            }
            return Optional.empty();
        }
        current = null;
        byte[] key = new byte[32];
        random.nextBytes(key);
        String token = HexFormat.of().formatHex(key);
        jdbc.sql("INSERT INTO extension_link (token_hash) VALUES (:h)").param("h", hash(token)).update();
        return Optional.of(token);
    }

    boolean isConnected(String token) {
        return token != null && jdbc.sql("UPDATE extension_link SET last_used_at = now() WHERE token_hash = :h")
                .param("h", hash(token)).update() == 1;
    }

    /** Proof of being this app on this port, one for each connected browser (see the class comment). */
    List<String> proofs(String nonce, int port) {
        return jdbc.sql("SELECT token_hash FROM extension_link").query(String.class).list().stream()
                .map(h -> hmac(h, nonce + ":" + port)).toList();
    }

    private static String hmac(String key, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e); // every Java runtime has HmacSHA256
        }
    }

    long count() {
        return jdbc.sql("SELECT count(*) FROM extension_link").query(Long.class).single();
    }

    Optional<Instant> lastUsed() {
        return jdbc.sql("SELECT last_used_at FROM extension_link WHERE last_used_at IS NOT NULL ORDER BY last_used_at DESC LIMIT 1")
                .query((rs, n) -> rs.getTimestamp(1).toInstant()).optional();
    }

    void disconnectAll() {
        jdbc.sql("DELETE FROM extension_link").update();
    }

    /** For tests of the five-minute limit. */
    void useClock(Clock clock) {
        this.clock = clock;
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java runtime has SHA-256
        }
    }
}
