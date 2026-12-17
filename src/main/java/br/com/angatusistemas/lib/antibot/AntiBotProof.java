package br.com.angatusistemas.lib.antibot;

import br.com.angatusistemas.lib.database.Saveable;
import br.com.angatusistemas.lib.database.Table;

/**
 * A solved challenge and the single-use proof issued for it, one row per challenge: it is what stops a challenge or
 * a proof being used twice. No address is kept, only its keyed digest of the day.
 *
 * @author Angatu Sistemas
 */
@Table("antibot_proofs")
class AntiBotProof extends Saveable {

    String id;
    String action;
    String browserHash;
    String clientHash;
    String tokenHash;
    long createdAt;
    long tokenExpiresAt;
    // Zero while the proof is free.
    long consumedAt;
    long purgeAt;

    AntiBotProof() {
    }

    @Override
    public String getId() {
        return id;
    }
}
