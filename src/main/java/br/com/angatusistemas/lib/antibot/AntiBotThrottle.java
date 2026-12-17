package br.com.angatusistemas.lib.antibot;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory count of solved challenges per network and minute: it bounds how many rows one network can write,
 * without punishing it. Past the limit the answer is a short wait, never a block, and a full map limits nobody.
 *
 * @author Angatu Sistemas
 */
final class AntiBotThrottle {

    // A /64 (or an IPv4 address) may solve this many per minute; a whole IPv6 /48 sixteen times as many.
    static final int PER_NETWORK = 300;
    static final int PER_WIDE_NETWORK = PER_NETWORK * 16;

    private static final long WINDOW_MS = 60_000;
    private static final int MAX_KEYS = 50_000;

    private record Window(long number, int count) {
    }

    private static final Map<String, Window> COUNTS = new ConcurrentHashMap<>();

    private AntiBotThrottle() {
        throw new UnsupportedOperationException("Utility class, not to be instantiated");
    }

    // Seconds to wait, or zero while the network is under its limit; a null network is never limited.
    static long waitSeconds(String network, int limit, long now) {
        if (network == null) return 0;
        Window window = COUNTS.get(network);
        if (window == null || window.number() != now / WINDOW_MS || window.count() < limit) return 0;
        return (WINDOW_MS - now % WINDOW_MS + 999) / 1000;
    }

    static void count(String network, long now) {
        if (network == null || (COUNTS.size() >= MAX_KEYS && !COUNTS.containsKey(network))) return;
        long number = now / WINDOW_MS;
        COUNTS.merge(network, new Window(number, 1),
                (old, one) -> old.number() == number ? new Window(number, old.count() + 1) : one);
    }

    static void sweep(long now) {
        COUNTS.values().removeIf(window -> window.number() < now / WINDOW_MS);
    }
}
