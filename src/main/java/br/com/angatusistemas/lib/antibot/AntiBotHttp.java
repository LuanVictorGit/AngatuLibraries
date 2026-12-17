package br.com.angatusistemas.lib.antibot;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import br.com.angatusistemas.lib.console.Console;
import br.com.angatusistemas.lib.dependencies.Dependencies;
import br.com.angatusistemas.lib.env.Env;
import br.com.angatusistemas.lib.javalin.IP;
import br.com.angatusistemas.lib.javalin.JavalinAPI;
import br.com.angatusistemas.lib.task.Task;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpResponseException;

/**
 * The anti-bot's HTTP face: the challenge and solve routes, the frontend script, the browser cookie and the check a
 * protected route makes. The routes are outside the rate limiter on purpose: its punishment can block a whole mobile
 * carrier address for good, asking for a challenge costs no database access, nothing is written before a valid
 * proof of work, and {@code AntiBotThrottle} bounds what one network can solve.
 *
 * @author Angatu Sistemas
 */
final class AntiBotHttp {

    static final String SCRIPT_PATH = "/antibot/antibot.js";
    static final String CHALLENGE_PATH = "/antibot/v1/challenge";
    static final String SOLVE_PATH = "/antibot/v1/solve";
    static final String TOKEN_HEADER = "X-AntiBot-Token";
    static final String REASON_HEADER = "X-AntiBot-Reason";
    static final String TOKEN_FIELD = "antibotToken";

    static final long CHALLENGE_TTL_MS = Duration.ofMinutes(30).toMillis();
    static final long TOKEN_TTL_MS = Duration.ofMinutes(3).toMillis();
    // The checkbox only counts after this, on the server's clock.
    static final long CONFIRM_WAIT_MS = 600;

    private static final int MAX_BODY = 4096;
    private static final long PURGE_INTERVAL_MS = Duration.ofMinutes(10).toMillis();
    private static final Pattern BROWSER = Pattern.compile("[A-Za-z0-9_-]{32}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{22}\\.[A-Za-z0-9_-]{43}");
    private static final Gson GSON = new Gson();

    private static volatile byte[] secret;

    private AntiBotHttp() {
        throw new UnsupportedOperationException("Utility class, not to be instantiated");
    }

    // Once per process.
    static void start() {
        secret = configuredSecret();
        AntiBotStore.createIndexes();
        JavalinAPI.addUnlimitedPath("/antibot/*");
        Task.runTimerWithFixedDelay(AntiBotHttp::purge, PURGE_INTERVAL_MS, PURGE_INTERVAL_MS);
        Task.runTimerWithFixedDelay(AntiBotHttp::sweep, 60_000, 60_000);
    }

    // On every server instance, since a failed start may be retried with a new one.
    static void register(Javalin javalin) {
        javalin.unsafe.routes.get(SCRIPT_PATH, AntiBotHttp::script);
        javalin.unsafe.routes.post(CHALLENGE_PATH, AntiBotHttp::challenge);
        javalin.unsafe.routes.post(SOLVE_PATH, AntiBotHttp::solve);
        Console.log("Anti-bot active at %s", SCRIPT_PATH);
    }

    static void require(Context ctx, String action, AntiBotPolicy policy, String subject) {
        String browser = browser(ctx);
        if (browser == null) throw refuse(ctx, 403, "COOKIE_REQUIRED");
        String token = token(ctx);
        if (token == null) throw refuse(ctx, 403, "TOKEN_MISSING");
        if (!TOKEN.matcher(token).matches()) throw refuse(ctx, 403, "TOKEN_INVALID");

        long now = System.currentTimeMillis();
        int dot = token.indexOf('.');
        AntiBotStore.Spent spent = AntiBotStore.consume(token.substring(0, dot),
                AntiBotChallenge.digest(token.substring(dot + 1)), action, AntiBotChallenge.digest(browser),
                slots(action, policy, subject, now), now);
        if (spent.refusal() == null) return;
        if (spent.refusal() == AntiBotStore.Refusal.RATE_LIMITED) {
            ctx.header("Retry-After", String.valueOf((spent.retryAfterMs() + 999) / 1000));
            throw refuse(ctx, 429, spent.refusal().name());
        }
        throw refuse(ctx, 403, spent.refusal().name());
    }

    private static List<AntiBotStore.Slot> slots(String action, AntiBotPolicy policy, String subject, long now) {
        List<AntiBotStore.Slot> slots = new ArrayList<>();
        for (AntiBotPolicy.Quota quota : policy.subjectQuotas()) {
            slots.add(slot("subject", action, subject.trim().toLowerCase(Locale.ROOT), quota, now));
        }
        for (AntiBotPolicy.Quota quota : policy.globalQuotas()) slots.add(slot("global", action, "", quota, now));
        return slots;
    }

    private static AntiBotStore.Slot slot(String scope, String action, String subject, AntiBotPolicy.Quota quota,
                                          long now) {
        long window = quota.window().toMillis();
        long bucket = now / window;
        String id = AntiBotChallenge.sign(secret,
                String.join("\n", "quota", scope, action, subject, String.valueOf(window), String.valueOf(bucket)));
        return new AntiBotStore.Slot(id, quota.limit(), (bucket + 1) * window);
    }

    // Read from the JAR on every request: the library keeps no content cache.
    private static void script(Context ctx) {
        try (InputStream in = AntiBotHttp.class.getResourceAsStream("/angatu/antibot/antibot.js")) {
            if (in == null) throw new IllegalStateException("antibot.js is not in the library JAR");
            ctx.header("Cache-Control", "no-store");
            ctx.contentType("text/javascript; charset=utf-8").result(in.readAllBytes());
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read antibot.js", e);
        }
    }

    private static void challenge(Context ctx) {
        JsonObject body = body(ctx);
        String action = text(body, "action");
        AntiBotPolicy policy = AntiBot.policyOf(action);
        if (policy == null) throw refuse(ctx, 400, "ACTION_UNKNOWN");

        String browser = browser(ctx);
        if (browser == null) {
            browser = AntiBotChallenge.random(24);
            setCookie(ctx, browser);
        }
        AntiBotRisk.Level level = policy.alwaysConfirm() ? AntiBotRisk.Level.MEDIUM : AntiBotRisk.Level.LOW;
        answer(ctx, challengeBody(action, level, AntiBotChallenge.digest(browser)));
    }

    private static Map<String, Object> challengeBody(String action, AntiBotRisk.Level level, String browserHash) {
        AntiBotChallenge challenge = AntiBotChallenge.issue(secret, action, level, browserHash,
                System.currentTimeMillis(), CHALLENGE_TTL_MS);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "challenge");
        body.put("challenge", challenge.text());
        body.put("bits", level.bits);
        body.put("count", AntiBotRisk.Level.PUZZLES);
        body.put("confirm", level.confirm);
        body.put("waitMs", level.confirm ? CONFIRM_WAIT_MS : 0);
        return body;
    }

    private static void solve(Context ctx) {
        long now = System.currentTimeMillis();
        String network = IP.networkKey(ctx);
        String wideNetwork = IP.widerNetworkKey(ctx);
        long wait = Math.max(AntiBotThrottle.waitSeconds(network, AntiBotThrottle.PER_NETWORK, now),
                AntiBotThrottle.waitSeconds(wideNetwork, AntiBotThrottle.PER_WIDE_NETWORK, now));
        if (wait > 0) {
            ctx.header("Retry-After", String.valueOf(wait));
            throw refuse(ctx, 429, "SOLVE_BUSY");
        }
        JsonObject body = body(ctx);
        String browser = browser(ctx);
        if (browser == null) throw refuse(ctx, 403, "COOKIE_REQUIRED");
        String browserHash = AntiBotChallenge.digest(browser);

        AntiBotChallenge challenge = AntiBotChallenge.read(secret, text(body, "challenge"), browserHash);
        if (challenge == null) throw refuse(ctx, 403, "CHALLENGE_INVALID");
        AntiBotPolicy policy = AntiBot.policyOf(challenge.action());
        if (policy == null || now > challenge.expiresAt()) throw refuse(ctx, 403, "CHALLENGE_EXPIRED");
        if (!challenge.solvedBy(solutions(body))) throw refuse(ctx, 403, "CHALLENGE_FAILED");
        long elapsed = now - challenge.issuedAt();
        if (challenge.level().confirm && (!flag(body, "confirmed") || elapsed < CONFIRM_WAIT_MS)) {
            throw refuse(ctx, 403, "CHALLENGE_UNCONFIRMED");
        }
        // Counted only after real work, so that rubbish from a shared address spends nobody's budget.
        AntiBotThrottle.count(network, now);
        AntiBotThrottle.count(wideNetwork, now);
        // A replay costs one read by primary key and goes no further.
        if (AntiBotStore.exists(challenge.id())) throw refuse(ctx, 403, "CHALLENGE_USED");

        String clientHash = clientHash(network, now);
        AntiBotRisk.Level needed = AntiBotRisk.assess(challenge.level(), new AntiBotRisk.Signals(
                AntiBotStore.clientHasAtLeast(clientHash, AntiBotRisk.BUSY_CLIENT, now),
                AntiBotStore.clientHasAtLeast(clientHash, AntiBotRisk.FLOODED_CLIENT, now),
                AntiBotStore.actionHasAtLeast(challenge.action(), policy.surgeThreshold(), now),
                elapsed, number(body, "interactions"), flag(body, "webdriver")));
        if (needed != challenge.level()) {
            answer(ctx, challengeBody(challenge.action(), needed, browserHash));
            return;
        }

        String secretPart = AntiBotChallenge.random(32);
        AntiBotProof proof = new AntiBotProof();
        proof.id = challenge.id();
        proof.action = challenge.action();
        proof.browserHash = browserHash;
        proof.clientHash = clientHash;
        proof.tokenHash = AntiBotChallenge.digest(secretPart);
        proof.createdAt = now;
        proof.tokenExpiresAt = now + TOKEN_TTL_MS;
        // Kept while the challenge could be replayed.
        proof.purgeAt = Math.max(challenge.expiresAt(), proof.tokenExpiresAt) + Duration.ofMinutes(1).toMillis();
        if (!AntiBotStore.issue(proof)) throw refuse(ctx, 403, "CHALLENGE_USED");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("token", challenge.id() + "." + secretPart);
        out.put("expiresIn", TOKEN_TTL_MS / 1000);
        answer(ctx, out);
    }

    private static void purge() {
        AntiBotStore.purge(System.currentTimeMillis());
    }

    private static void sweep() {
        AntiBotThrottle.sweep(System.currentTimeMillis());
    }

    // The address's keyed digest of the day; null for a private or unreadable address, which counts for nobody.
    private static String clientHash(String network, long now) {
        if (network == null) return null;
        LocalDate day = LocalDate.ofInstant(Instant.ofEpochMilli(now), ZoneOffset.UTC);
        return AntiBotChallenge.sign(secret, "client\n" + day + "\n" + network);
    }

    private static byte[] configuredSecret() {
        String value = setting("ANTIBOT_SECRET");
        if (value == null || value.isBlank()) return AntiBotStore.sharedSecret();
        if (value.length() < 32) throw new IllegalStateException("ANTIBOT_SECRET needs at least 32 characters");
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String setting(String key) {
        return Dependencies.isPresent("io.github.cdimascio.dotenv.Dotenv") ? Env.get().get(key) : System.getenv(key);
    }

    // Plain HTTP only reaches a browser on loopback or in a LAN test, where a Secure cookie would never come back.
    private static boolean secureCookie(Context ctx) {
        if ("false".equalsIgnoreCase(setting("ANTIBOT_COOKIE_SECURE"))) return false;
        String host = ctx.host();
        if (host == null) return true;
        String name = host.startsWith("[") ? host.substring(0, host.indexOf(']') + 1) : host.split(":", 2)[0];
        return !(name.equals("localhost") || name.equals("127.0.0.1") || name.equals("[::1]"));
    }

    private static String cookieName(boolean secure) {
        return secure ? "__Host-angatu_ab" : "angatu_ab";
    }

    private static String browser(Context ctx) {
        String value = ctx.cookie(cookieName(secureCookie(ctx)));
        return value != null && BROWSER.matcher(value).matches() ? value : null;
    }

    private static void setCookie(Context ctx, String value) {
        boolean secure = secureCookie(ctx);
        ctx.res().addHeader("Set-Cookie", cookieName(secure) + "=" + value + "; Path=/; Max-Age=86400; HttpOnly; "
                + "SameSite=Lax" + (secure ? "; Secure" : ""));
    }

    // Header first, then the form field or the JSON field, chosen by the content type.
    private static String token(Context ctx) {
        String header = ctx.header(TOKEN_HEADER);
        if (header != null && !header.isBlank()) return header.trim();
        String type = ctx.contentType();
        if (type == null) return null;
        String field = null;
        if (type.startsWith("application/x-www-form-urlencoded") || type.startsWith("multipart/form-data")) {
            field = ctx.formParam(TOKEN_FIELD);
        } else if (type.startsWith("application/json")) {
            field = text(parse(ctx.body()), TOKEN_FIELD);
        }
        return field == null || field.isBlank() ? null : field.trim();
    }

    private static JsonObject body(Context ctx) {
        if (ctx.contentLength() > MAX_BODY) throw refuse(ctx, 413, "REQUEST_INVALID");
        String raw = ctx.body();
        JsonObject body = raw.length() > MAX_BODY ? null : parse(raw);
        if (body == null) throw refuse(ctx, 400, "REQUEST_INVALID");
        return body;
    }

    private static JsonObject parse(String raw) {
        try {
            JsonElement parsed = JsonParser.parseString(raw);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (JsonParseException e) {
            return null;
        }
    }

    private static String text(JsonObject body, String name) {
        JsonElement value = body == null ? null : body.get(name);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString() : null;
    }

    private static boolean flag(JsonObject body, String name) {
        JsonElement value = body.get(name);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()
                && value.getAsBoolean();
    }

    private static int number(JsonObject body, String name) {
        JsonElement value = body.get(name);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
                ? value.getAsInt() : 0;
    }

    private static List<Long> solutions(JsonObject body) {
        JsonElement value = body.get("solutions");
        if (value == null || !value.isJsonArray()) return null;
        JsonArray array = value.getAsJsonArray();
        if (array.size() != AntiBotRisk.Level.PUZZLES) return null;
        List<Long> solutions = new ArrayList<>(array.size());
        for (JsonElement item : array) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isNumber()) return null;
            solutions.add(item.getAsLong());
        }
        return solutions;
    }

    private static void answer(Context ctx, Map<String, Object> body) {
        ctx.header("Cache-Control", "no-store");
        ctx.contentType("application/json; charset=utf-8").result(GSON.toJson(body));
    }

    // The reason travels in a header too, so the frontend reads it whatever the project's error format is.
    private static HttpResponseException refuse(Context ctx, int status, String reason) {
        ctx.header(REASON_HEADER, reason);
        String message = switch (reason) {
            case "COOKIE_REQUIRED" -> "Ative os cookies do navegador para continuar.";
            case "RATE_LIMITED" -> "Muitas tentativas. Aguarde um pouco e tente de novo.";
            case "SOLVE_BUSY" -> "A verificação de segurança está ocupada. Aguarde um instante e tente de novo.";
            default -> "Não foi possível concluir a verificação de segurança. Tente de novo.";
        };
        return new HttpResponseException(status, message, Map.of("reason", reason));
    }
}
