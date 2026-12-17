package br.com.angatusistemas.lib.antibot;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The stateless challenge: {@code 1.id.action.issuedAt.expiresAt.level.mac}, signed together with the digest of the
 * browser's cookie, so that asking for one costs the server no database access. The proof of work is one nonce per
 * puzzle such that SHA-256 of {@code challenge:index:nonce} starts with the level's number of zero bits.
 *
 * @author Angatu Sistemas
 */
record AntiBotChallenge(String id, String action, long issuedAt, long expiresAt, AntiBotRisk.Level level,
                        String text) {

    private static final String VERSION = "1";
    private static final long MAX_NONCE = Integer.MAX_VALUE;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{22}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

    static AntiBotChallenge issue(byte[] secret, String action, AntiBotRisk.Level level, String browserHash,
                                  long now, long ttlMs) {
        String id = random(16);
        String payload = VERSION + "." + id + "." + action + "." + now + "." + (now + ttlMs) + "." + level.name();
        return new AntiBotChallenge(id, action, now, now + ttlMs, level,
                payload + "." + sign(secret, payload + "\n" + browserHash));
    }

    // Null when the text is not one this server signed for this browser; expiry is the caller's to check.
    static AntiBotChallenge read(byte[] secret, String text, String browserHash) {
        if (text == null || text.length() > 300) return null;
        String[] part = text.split("\\.", -1);
        if (part.length != 7 || !VERSION.equals(part[0]) || !ID.matcher(part[1]).matches()) return null;
        String payload = text.substring(0, text.lastIndexOf('.'));
        if (!constantEquals(sign(secret, payload + "\n" + browserHash), part[6])) return null;
        try {
            return new AntiBotChallenge(part[1], part[2], Long.parseLong(part[3]), Long.parseLong(part[4]),
                    AntiBotRisk.Level.valueOf(part[5]), text);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    boolean solvedBy(List<Long> solutions) {
        if (solutions == null || solutions.size() != AntiBotRisk.Level.PUZZLES) return false;
        MessageDigest digest = sha256();
        for (int i = 0; i < solutions.size(); i++) {
            Long nonce = solutions.get(i);
            if (nonce == null || nonce < 0 || nonce > MAX_NONCE) return false;
            byte[] hash = digest.digest((text + ":" + i + ":" + nonce).getBytes(StandardCharsets.UTF_8));
            if (leadingZeroBits(hash) < level.bits) return false;
        }
        return true;
    }

    static int leadingZeroBits(byte[] hash) {
        int bits = 0;
        for (byte b : hash) {
            if (b == 0) {
                bits += 8;
                continue;
            }
            return bits + Integer.numberOfLeadingZeros(b & 0xff) - 24;
        }
        return bits;
    }

    static String random(int bytes) {
        byte[] drawn = new byte[bytes];
        RANDOM.nextBytes(drawn);
        return ENCODER.encodeToString(drawn);
    }

    static String sign(byte[] secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return ENCODER.encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("The platform does not offer HmacSHA256", e);
        }
    }

    static String digest(String value) {
        return ENCODER.encodeToString(sha256().digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    static boolean constantEquals(String a, String b) {
        return a != null && b != null
                && MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("The platform does not offer SHA-256", e);
        }
    }
}
