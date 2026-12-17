package br.com.angatusistemas.lib.antibot;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import br.com.angatusistemas.lib.database.Saveable;

/**
 * Every database operation of the anti-bot. The two decisions that must happen once (issuing a proof for a
 * challenge and spending it) run inside a transaction, which holds the writer turn from the first read.
 *
 * @author Angatu Sistemas
 */
final class AntiBotStore {

    static final long WINDOW_MS = Duration.ofMinutes(10).toMillis();

    enum Refusal {
        TOKEN_INVALID, ACTION_MISMATCH, TOKEN_ALREADY_USED, TOKEN_EXPIRED, RATE_LIMITED
    }

    record Spent(Refusal refusal, long retryAfterMs) {

        static final Spent ACCEPTED = new Spent(null, 0);
    }

    // A quota already resolved to its counter row.
    record Slot(String counterId, int limit, long windowMs) {
    }

    private AntiBotStore() {
        throw new UnsupportedOperationException("Utility class, not to be instantiated");
    }

    static void createIndexes() {
        Saveable.createIndex(AntiBotProof.class, "clientHash", "createdAt");
        Saveable.createIndex(AntiBotProof.class, "action", "consumedAt");
        Saveable.createIndex(AntiBotProof.class, "purgeAt");
        Saveable.createIndex(AntiBotCounter.class, "expiresAt");
    }

    static byte[] sharedSecret() {
        String value = Saveable.computeInTransaction(() -> {
            AntiBotSecret saved = Saveable.findById(AntiBotSecret.class, AntiBotSecret.ID);
            if (saved == null) {
                saved = new AntiBotSecret();
                saved.id = AntiBotSecret.ID;
                saved.value = AntiBotChallenge.random(32);
                saved.save();
            }
            return saved.value;
        });
        return value.getBytes(StandardCharsets.UTF_8);
    }

    // True when this client has at least this many proofs in the window; reads one row at most.
    static boolean clientHasAtLeast(String clientHash, int threshold, long now) {
        return clientHash != null && hasAtLeast("clientHash", clientHash, threshold, now);
    }

    static boolean actionHasAtLeast(String action, int threshold, long now) {
        return threshold > 0 && hasAtLeast("action", action, threshold, now);
    }

    // By action only spent proofs count, so that a script solving and discarding cannot fake a surge.
    static String countSql(String field) {
        String time = field.equals("action") ? "consumedAt" : "createdAt";
        return "SELECT data FROM \"" + Saveable.tableName(AntiBotProof.class) + "\" WHERE json_extract(data, '$."
                + field + "') = ? AND json_extract(data, '$." + time + "') >= ? LIMIT 1 OFFSET ?";
    }

    private static boolean hasAtLeast(String field, String value, int threshold, long now) {
        return !Saveable.query(AntiBotProof.class, countSql(field), value, now - WINDOW_MS, threshold - 1).isEmpty();
    }

    static boolean exists(String proofId) {
        return Saveable.findById(AntiBotProof.class, proofId) != null;
    }

    // Records the solved challenge and its proof. False when the challenge was already solved: each one gives one
    // proof, and a lost response is answered by asking for a new challenge.
    static boolean issue(AntiBotProof proof) {
        return Saveable.computeInTransaction(() -> {
            if (exists(proof.id)) return false;
            proof.save();
            return true;
        });
    }

    // Spends the proof and counts its quotas together: a refused quota leaves both untouched.
    static Spent consume(String proofId, String tokenHash, String action, String browserHash, List<Slot> slots,
                         long now) {
        // A read first: a flood of made-up tokens must not take turns at the single writer.
        if (Saveable.findById(AntiBotProof.class, proofId) == null) return new Spent(Refusal.TOKEN_INVALID, 0);
        return Saveable.computeInTransaction(() -> {
            AntiBotProof proof = Saveable.findById(AntiBotProof.class, proofId);
            if (proof == null || !AntiBotChallenge.constantEquals(proof.tokenHash, tokenHash)
                    || !AntiBotChallenge.constantEquals(proof.browserHash, browserHash)) {
                return new Spent(Refusal.TOKEN_INVALID, 0);
            }
            if (!action.equals(proof.action)) return new Spent(Refusal.ACTION_MISMATCH, 0);
            if (proof.consumedAt > 0) return new Spent(Refusal.TOKEN_ALREADY_USED, 0);
            if (now > proof.tokenExpiresAt) return new Spent(Refusal.TOKEN_EXPIRED, 0);

            List<AntiBotCounter> counters = new ArrayList<>(slots.size());
            long retryAfter = 0;
            for (Slot slot : slots) {
                AntiBotCounter counter = Saveable.findById(AntiBotCounter.class, slot.counterId());
                // The window opens at its first accepted proof, so with a limit of one, two proofs are never accepted
                // less than a window apart, which a window aligned to the clock would allow at its boundary.
                if (counter == null || counter.expiresAt <= now) {
                    counter = new AntiBotCounter();
                    counter.id = slot.counterId();
                    counter.expiresAt = now + slot.windowMs();
                }
                if (counter.count >= slot.limit()) retryAfter = Math.max(retryAfter, counter.expiresAt - now);
                counters.add(counter);
            }
            if (retryAfter > 0) return new Spent(Refusal.RATE_LIMITED, retryAfter);

            for (AntiBotCounter counter : counters) {
                counter.count++;
                counter.save();
            }
            proof.consumedAt = now;
            proof.save();
            return Spent.ACCEPTED;
        });
    }

    static void purge(long now) {
        Saveable.query(AntiBotProof.class, "DELETE FROM \"" + Saveable.tableName(AntiBotProof.class)
                + "\" WHERE json_extract(data, '$.purgeAt') < ?", now);
        Saveable.query(AntiBotCounter.class, "DELETE FROM \"" + Saveable.tableName(AntiBotCounter.class)
                + "\" WHERE json_extract(data, '$.expiresAt') < ?", now);
    }
}
