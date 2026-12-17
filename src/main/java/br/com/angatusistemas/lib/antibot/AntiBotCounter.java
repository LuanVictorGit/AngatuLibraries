package br.com.angatusistemas.lib.antibot;

import br.com.angatusistemas.lib.database.Saveable;
import br.com.angatusistemas.lib.database.Table;

/**
 * The count of one quota window. The id is a keyed digest of the quota, the action, the subject and the window, so
 * no phone or e-mail is stored.
 *
 * @author Angatu Sistemas
 */
@Table("antibot_counters")
class AntiBotCounter extends Saveable {

    String id;
    int count;
    long expiresAt;

    AntiBotCounter() {
    }

    @Override
    public String getId() {
        return id;
    }
}
