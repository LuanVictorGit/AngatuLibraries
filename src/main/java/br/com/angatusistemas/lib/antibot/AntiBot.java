package br.com.angatusistemas.lib.antibot;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import io.javalin.Javalin;
import io.javalin.http.Context;

/**
 * Anti-bot built into the library: protects a sensitive route (sending an SMS or e-mail code, sign-in, sign-up,
 * public form) with a single-use proof bound to the action, the visitor's browser and an expiry, with no external
 * service. Declare the actions with {@link #protect} <strong>before</strong> {@code new AngatuLib(...)}, load
 * {@code <script src="/antibot/antibot.js" defer></script>} on the page and call {@link #require} at the top of the
 * protected route. The server alone decides; the difficulty rises with risk (a proof of work and, above it, a
 * checkbox) and a visitor is never blocked by score. The only refusals are a missing, wrong, expired or spent proof
 * and, when the policy declares them, the per-subject and global quotas that protect what the action costs. The page
 * and the protected route must share the same origin. The checkbox and what the page reports about itself do not
 * stop a script: an action that costs money or sends a message needs quotas in its policy.
 *
 * @author Angatu Sistemas
 */
public final class AntiBot {

    private static final Pattern ACTION = Pattern.compile("[a-z0-9_-]{1,40}");
    private static final Map<String, AntiBotPolicy> ACTIONS = new ConcurrentHashMap<>();
    private static volatile boolean registered;

    private AntiBot() {
        throw new UnsupportedOperationException("Utility class, not to be instantiated");
    }

    // Declares an action with the standard policy: an invisible proof of work, escalating only when risk appears.
    public static void protect(String action) {
        protect(action, AntiBotPolicy.standard());
    }

    // Declares an action; only declared actions can be asked for or accepted. Must run before the server starts.
    public static void protect(String action, AntiBotPolicy policy) {
        Objects.requireNonNull(policy, "policy");
        if (action == null || !ACTION.matcher(action).matches()) {
            throw new IllegalArgumentException("Invalid action name (a-z, 0-9, '_' and '-', up to 40): " + action);
        }
        if (registered) {
            throw new IllegalStateException("AntiBot.protect(\"" + action + "\") must run before new AngatuLib(...)");
        }
        ACTIONS.put(action, policy);
    }

    // Spends the request's proof for this action; refuses with 403 before the route does anything.
    public static void require(Context ctx, String action) {
        require(ctx, action, null);
    }

    // As above, and counts the policy's quotas for the subject (a normalised phone or e-mail) in the same
    // transaction that spends the proof; refuses with 429 when a quota is exhausted.
    public static void require(Context ctx, String action, String subject) {
        AntiBotPolicy policy = policyOf(action);
        if (policy == null) {
            throw new IllegalStateException("Action \"" + action + "\" was not declared with AntiBot.protect");
        }
        if (!registered) {
            throw new IllegalStateException("The anti-bot is not running: call AntiBot.protect before new AngatuLib(...)");
        }
        if (!policy.subjectQuotas().isEmpty() && (subject == null || subject.isBlank())) {
            throw new IllegalArgumentException("Action \"" + action + "\" has a per-subject quota: pass the subject");
        }
        AntiBotHttp.require(ctx, action, policy, subject);
    }

    // Internal, called by JavalinAPI before each server start; does nothing for a project with no action.
    public static void register(Javalin javalin) {
        if (ACTIONS.isEmpty()) return;
        if (!registered) {
            AntiBotHttp.start();
            registered = true;
        }
        AntiBotHttp.register(javalin);
    }

    static AntiBotPolicy policyOf(String action) {
        return action == null ? null : ACTIONS.get(action);
    }
}
