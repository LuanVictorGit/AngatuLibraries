package br.com.angatusistemas.lib.antibot;

import br.com.angatusistemas.lib.database.Saveable;
import br.com.angatusistemas.lib.database.Table;

/**
 * The server's signing key, drawn once and kept in the project's own database when {@code ANTIBOT_SECRET} is not
 * set, so that quotas and challenges survive a restart without configuration.
 *
 * @author Angatu Sistemas
 */
@Table("antibot_secret")
class AntiBotSecret extends Saveable {

    static final String ID = "signing-key";

    String id;
    String value;

    AntiBotSecret() {
    }

    @Override
    public String getId() {
        return id;
    }
}
