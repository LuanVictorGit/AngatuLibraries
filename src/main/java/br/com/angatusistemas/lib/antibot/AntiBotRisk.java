package br.com.angatusistemas.lib.antibot;

/**
 * The difficulty of a challenge and the rule that raises it. A pure function: the signals arrive ready, and nothing
 * here reads the database, the request or the clock. No signal blocks; the strongest one only asks for more work
 * and the checkbox.
 *
 * @author Angatu Sistemas
 */
final class AntiBotRisk {

    // bits: leading zero bits of each of the puzzles; confirm: the checkbox is asked.
    enum Level {
        LOW(10, false), MEDIUM(12, true), HIGH(13, true);

        static final int PUZZLES = 16;

        final int bits;
        final boolean confirm;

        Level(int bits, boolean confirm) {
            this.bits = bits;
            this.confirm = confirm;
        }
    }

    // Accepted proofs of the same address in ten minutes: from here on the visitor gets the checkbox, then harder
    // work. Generous on purpose: a mobile carrier puts many people behind one address.
    static final int BUSY_CLIENT = 10;
    static final int FLOODED_CLIENT = 40;

    // A proof answered this fast with no interaction at all does not come from a person at the screen.
    static final long TOO_FAST_MS = 800;

    record Signals(boolean busyClient, boolean floodedClient, boolean surge, long elapsedMs, int interactions,
                   boolean webdriver) {
    }

    private AntiBotRisk() {
        throw new UnsupportedOperationException("Utility class, not to be instantiated");
    }

    static Level assess(Level floor, Signals signals) {
        if (signals.floodedClient()) return Level.HIGH;
        boolean medium = signals.busyClient() || signals.surge() || signals.webdriver()
                || (signals.elapsedMs() < TOO_FAST_MS && signals.interactions() <= 0);
        Level level = medium ? Level.MEDIUM : Level.LOW;
        return level.compareTo(floor) > 0 ? level : floor;
    }
}
