package br.com.angatusistemas.lib.antibot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import br.com.angatusistemas.lib.database.Saveable;
import br.com.angatusistemas.lib.javalin.JavalinAPI;
import io.javalin.Javalin;

/**
 * The anti-bot against the real server, in process. Each case uses its own client address through
 * {@code X-Forwarded-For}, trusted because the test connects from loopback.
 *
 * @author Angatu Sistemas
 */
class AntiBotTest {

    @TempDir
    static Path directory;

    private static String base;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeAll
    static void startServer() {
        System.setProperty("angatu.db", directory.resolve("antibot.db").toString());
        AntiBot.protect("contact");
        AntiBot.protect("signup");
        AntiBot.protect("sms", AntiBotPolicy.sensitive().perSubject(2, Duration.ofHours(1)));
        AntiBot.protect("limited", AntiBotPolicy.standard().global(5, Duration.ofHours(1)));
        AntiBot.protect("busy");
        JavalinAPI.addUnlimitedPath("/api/t/*");

        Javalin app = JavalinAPI.setup(0, true, javalin -> {
            for (String action : List.of("contact", "signup", "limited", "busy")) {
                javalin.unsafe.routes.post("/api/t/" + action, ctx -> {
                    AntiBot.require(ctx, action);
                    ctx.result("done " + ctx.body());
                });
            }
            javalin.unsafe.routes.post("/api/t/sms", ctx -> {
                AntiBot.require(ctx, "sms", ctx.queryParam("phone"));
                ctx.result("sent");
            });
        });
        assertNotNull(app, "the server did not start");
        base = "http://127.0.0.1:" + app.port();
    }

    @AfterAll
    static void stopServer() {
        Javalin app = JavalinAPI.get();
        if (app != null) app.stop();
        Saveable.shutdown();
    }

    @Test
    @DisplayName("a solved proof is accepted once, and the route can still read the body")
    void acceptedOnceAndReplayRefused() throws Exception {
        Visitor visitor = new Visitor("203.0.113.1");
        String token = visitor.proof("contact");
        HttpResponse<String> first = visitor.post("/api/t/contact", "{\"antibotToken\":\"" + token + "\"}", null);
        assertEquals(200, first.statusCode(), first.body());
        assertTrue(first.body().contains(token), "the route lost the body");
        assertRefused(visitor.post("/api/t/contact", "{}", token), 403, "TOKEN_ALREADY_USED");
    }

    @Test
    @DisplayName("twenty requests with the same proof: exactly one gets through")
    void concurrentReuse() throws Exception {
        Visitor visitor = new Visitor("203.0.113.2");
        String token = visitor.proof("contact");
        List<Integer> status = together(20, i -> visitor.post("/api/t/contact", "{}", token).statusCode());
        assertEquals(1, status.stream().filter(s -> s == 200).count(), status.toString());
        assertEquals(19, status.stream().filter(s -> s == 403).count(), status.toString());
    }

    @Test
    @DisplayName("a proof is bound to the browser and to the action")
    void boundToBrowserAndAction() throws Exception {
        Visitor owner = new Visitor("203.0.113.3");
        Visitor thief = new Visitor("203.0.113.4");
        String token = owner.proof("contact");
        thief.proof("contact");
        assertRefused(thief.post("/api/t/contact", "{}", token), 403, "TOKEN_INVALID");
        assertRefused(owner.post("/api/t/signup", "{}", token), 403, "ACTION_MISMATCH");
        assertEquals(200, owner.post("/api/t/contact", "{}", token).statusCode(), "a refusal must not burn it");

        Visitor noCookie = new Visitor("203.0.113.5");
        assertRefused(noCookie.post("/api/t/contact", "{}", owner.proof("contact")), 403, "COOKIE_REQUIRED");
        assertRefused(owner.post("/api/t/contact", "{}", null), 403, "TOKEN_MISSING");
        assertRefused(owner.post("/api/t/contact", "{}", "x.y"), 403, "TOKEN_INVALID");
    }

    @Test
    @DisplayName("an expired proof is refused")
    void expiredProof() throws Exception {
        Visitor visitor = new Visitor("203.0.113.6");
        String token = visitor.proof("contact");
        Saveable.mutate(AntiBotProof.class, token.substring(0, token.indexOf('.')), p -> p.tokenExpiresAt = 1);
        assertRefused(visitor.post("/api/t/contact", "{}", token), 403, "TOKEN_EXPIRED");
    }

    @Test
    @DisplayName("wrong work, a forged challenge and a used challenge issue nothing")
    void forgedAndReplayedChallenges() throws Exception {
        Visitor visitor = new Visitor("203.0.113.7");
        JsonObject challenge = visitor.challenge("contact");
        long before = Saveable.count(AntiBotProof.class);

        assertRefused(visitor.solve(challenge, zeros(), false), 403, "CHALLENGE_FAILED");
        JsonObject forged = challenge.deepCopy();
        forged.addProperty("challenge", challenge.get("challenge").getAsString().replace(".contact.", ".signup."));
        assertRefused(visitor.solve(forged, zeros(), false), 403, "CHALLENGE_INVALID");
        assertRefused(new Visitor("203.0.113.8").solve(challenge, zeros(), false), 403, "COOKIE_REQUIRED");
        assertEquals(before, Saveable.count(AntiBotProof.class), "a refused solve must not write");

        JsonArray work = work(challenge);
        String token = json(visitor.solve(challenge, work, false)).get("token").getAsString();
        assertEquals(200, visitor.post("/api/t/contact", "{}", token).statusCode());
        assertRefused(visitor.solve(challenge, work, false), 403, "CHALLENGE_USED");
    }

    @Test
    @DisplayName("concurrent solves of one challenge leave a single usable proof")
    void concurrentSolve() throws Exception {
        Visitor visitor = new Visitor("203.0.113.9");
        JsonObject challenge = visitor.challenge("contact");
        JsonArray work = work(challenge);
        long before = Saveable.count(AntiBotProof.class);
        List<HttpResponse<String>> answers = together(12, i -> visitor.solve(challenge, work, false));
        assertEquals(1, answers.stream().filter(a -> a.statusCode() == 200).count());
        for (HttpResponse<String> answer : answers) {
            if (answer.statusCode() != 200) assertRefused(answer, 403, "CHALLENGE_USED");
        }
        assertEquals(before + 1, Saveable.count(AntiBotProof.class));
    }

    @Test
    @DisplayName("a network solving in volume is asked to wait, and others are not")
    void crowdedNetworkWaits() throws Exception {
        Visitor visitor = new Visitor("203.0.113.50");
        JsonObject challenge = visitor.challenge("contact");
        for (int i = 0; i < AntiBotThrottle.PER_NETWORK; i++) {
            AntiBotThrottle.count("203.0.113.50", System.currentTimeMillis());
        }
        HttpResponse<String> busy = visitor.solve(challenge, work(challenge), false);
        assertRefused(busy, 429, "SOLVE_BUSY");
        assertTrue(Long.parseLong(busy.headers().firstValue("Retry-After").orElse("0")) > 0);
        assertNotNull(new Visitor("203.0.113.51").proof("contact"));
    }

    @Test
    @DisplayName("a quota opens again once its window has passed")
    void quotaReopens() throws Exception {
        Visitor visitor = new Visitor("10.0.0.3");
        for (int i = 0; i < 2; i++) {
            assertEquals(200, visitor.post("/api/t/sms?phone=5511999990003", "{}", visitor.proof("sms")).statusCode());
        }
        String token = visitor.proof("sms");
        assertRefused(visitor.post("/api/t/sms?phone=5511999990003", "{}", token), 429, "RATE_LIMITED");
        List<String> ids = new ArrayList<>();
        Saveable.forEach(AntiBotCounter.class, counter -> ids.add(counter.id));
        for (String id : ids) Saveable.mutate(AntiBotCounter.class, id, counter -> counter.expiresAt = 1);
        assertEquals(200, visitor.post("/api/t/sms?phone=5511999990003", "{}", token).statusCode());
    }

    @Test
    @DisplayName("the subject quota ignores letter case")
    void subjectCaseIsIgnored() throws Exception {
        Visitor visitor = new Visitor("10.0.0.2");
        assertEquals(200, visitor.post("/api/t/sms?phone=Ana@x.com", "{}", visitor.proof("sms")).statusCode());
        assertEquals(200, visitor.post("/api/t/sms?phone=ana@X.com", "{}", visitor.proof("sms")).statusCode());
        assertRefused(visitor.post("/api/t/sms?phone=ANA@x.com", "{}", visitor.proof("sms")), 429, "RATE_LIMITED");
    }

    @Test
    @DisplayName("the sensitive policy asks for the checkbox and counts the quota per destination")
    void confirmationAndSubjectQuota() throws Exception {
        Visitor visitor = new Visitor("203.0.113.11");
        JsonObject challenge = visitor.challenge("sms");
        assertTrue(challenge.get("confirm").getAsBoolean());
        JsonArray work = work(challenge);
        Thread.sleep(700);
        assertRefused(visitor.solve(challenge, work, false), 403, "CHALLENGE_UNCONFIRMED");

        assertEquals(200, visitor.post("/api/t/sms?phone=5511999990001", "{}", visitor.proof("sms")).statusCode());
        assertEquals(200, visitor.post("/api/t/sms?phone=5511999990001", "{}", visitor.proof("sms")).statusCode());
        String kept = visitor.proof("sms");
        HttpResponse<String> refused = visitor.post("/api/t/sms?phone=5511999990001", "{}", kept);
        assertRefused(refused, 429, "RATE_LIMITED");
        long wait = Long.parseLong(refused.headers().firstValue("Retry-After").orElse("0"));
        assertTrue(wait > 3590 && wait <= 3600, "the window must count from the first proof, not the clock: " + wait);
        assertEquals(200, visitor.post("/api/t/sms?phone=5511999990002", "{}", kept).statusCode(),
                "a refused quota must not spend the proof");
    }

    @Test
    @DisplayName("twenty proofs at once against a global quota of five: exactly five pass")
    void globalQuotaUnderConcurrency() throws Exception {
        Visitor visitor = new Visitor("10.0.0.1");
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < 20; i++) tokens.add(visitor.proof("limited"));
        List<Integer> status = together(20, i -> visitor.post("/api/t/limited", "{}", tokens.get(i)).statusCode());
        assertEquals(5, status.stream().filter(s -> s == 200).count(), status.toString());
        assertEquals(15, status.stream().filter(s -> s == 429).count(), status.toString());
    }

    @Test
    @DisplayName("a busy shared address gets harder work and the checkbox, never a refusal")
    void sharedAddressEscalatesAndNeverBlocks() throws Exception {
        Visitor crowd = new Visitor("198.51.100.20");
        int confirmations = 0;
        for (int i = 0; i < 45; i++) {
            if (crowd.proofAsking("busy")) confirmations++;
        }
        assertTrue(confirmations > 0, "the crowd never escalated");
        assertTrue(confirmations <= 45 - AntiBotRisk.BUSY_CLIENT, "the first visitors were escalated");
        assertEquals(200, crowd.post("/api/t/busy", "{}", crowd.proof("busy")).statusCode());
        assertEquals(false, new Visitor("198.51.100.21").challenge("busy").get("confirm").getAsBoolean());
    }

    @Test
    @DisplayName("risk rules only raise the difficulty")
    void riskRules() {
        AntiBotRisk.Signals calm = new AntiBotRisk.Signals(false, false, false, 5000, 3, false);
        assertEquals(AntiBotRisk.Level.LOW, AntiBotRisk.assess(AntiBotRisk.Level.LOW, calm));
        assertEquals(AntiBotRisk.Level.MEDIUM, AntiBotRisk.assess(AntiBotRisk.Level.MEDIUM, calm));
        assertEquals(AntiBotRisk.Level.LOW, AntiBotRisk.assess(AntiBotRisk.Level.LOW,
                new AntiBotRisk.Signals(false, false, false, 100, 1, false)));
        assertEquals(AntiBotRisk.Level.MEDIUM, AntiBotRisk.assess(AntiBotRisk.Level.LOW,
                new AntiBotRisk.Signals(false, false, false, 100, 0, false)));
        assertEquals(AntiBotRisk.Level.MEDIUM, AntiBotRisk.assess(AntiBotRisk.Level.LOW,
                new AntiBotRisk.Signals(false, false, true, 5000, 3, false)));
        assertEquals(AntiBotRisk.Level.HIGH, AntiBotRisk.assess(AntiBotRisk.Level.LOW,
                new AntiBotRisk.Signals(true, true, false, 5000, 3, false)));
    }

    @Test
    @DisplayName("the counts use the indexes, and the purge removes only what expired")
    void indexesAndPurge() throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("antibot.db"))) {
            for (String field : List.of("clientHash", "action")) {
                try (PreparedStatement ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + AntiBotStore.countSql(field))) {
                    ps.setString(1, "x");
                    ps.setLong(2, 0);
                    ps.setInt(3, 9);
                    try (ResultSet rs = ps.executeQuery()) {
                        assertTrue(rs.next());
                        assertTrue(rs.getString("detail").contains("USING INDEX"), rs.getString("detail"));
                    }
                }
            }
        }
        AntiBotCounter old = new AntiBotCounter();
        old.id = "old";
        old.expiresAt = 1;
        old.save();
        AntiBotCounter live = new AntiBotCounter();
        live.id = "live";
        live.expiresAt = Long.MAX_VALUE;
        live.save();
        AntiBotStore.purge(System.currentTimeMillis());
        assertEquals(false, Saveable.exists(AntiBotCounter.class, "old"));
        assertEquals(true, Saveable.exists(AntiBotCounter.class, "live"));
    }

    @Test
    @DisplayName("the script is served, the antibot routes are outside the rate limit and unknown actions are refused")
    void scriptRoutesAndDeclarations() throws Exception {
        HttpResponse<String> script = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/antibot/antibot.js")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, script.statusCode());
        assertTrue(script.body().contains("AngatuAntiBot"));

        Visitor visitor = new Visitor("203.0.113.30");
        for (int i = 0; i < 80; i++) visitor.challenge("contact");
        assertRefused(visitor.send("/antibot/v1/challenge", "{\"action\":\"nope\"}", null), 400, "ACTION_UNKNOWN");
        assertRefused(visitor.send("/antibot/v1/solve", "[]", null), 400, "REQUEST_INVALID");
        assertThrows(IllegalStateException.class, () -> AntiBot.protect("late"));
    }

    // ==================== Helpers ====================

    private static void assertRefused(HttpResponse<String> response, int status, String reason) {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals(reason, response.headers().firstValue("X-AntiBot-Reason").orElse(""), response.body());
    }

    private static JsonObject json(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static JsonArray zeros() {
        JsonArray solutions = new JsonArray();
        for (int i = 0; i < AntiBotRisk.Level.PUZZLES; i++) solutions.add(0);
        return solutions;
    }

    private static JsonArray work(JsonObject challenge) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        String text = challenge.get("challenge").getAsString();
        int bits = challenge.get("bits").getAsInt();
        JsonArray solutions = new JsonArray();
        for (int i = 0; i < challenge.get("count").getAsInt(); i++) {
            long nonce = 0;
            while (AntiBotChallenge.leadingZeroBits(
                    digest.digest((text + ":" + i + ":" + nonce).getBytes(StandardCharsets.UTF_8))) < bits) {
                nonce++;
            }
            solutions.add(nonce);
        }
        return solutions;
    }

    private interface Job<T> {
        T run(int index) throws Exception;
    }

    private static <T> List<T> together(int threads, Job<T> job) throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Callable<T>> calls = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int index = i;
                calls.add(() -> job.run(index));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> future : pool.invokeAll(calls)) results.add(future.get());
            return results;
        }
    }

    // One browser: its address and its anti-bot cookie.
    private static final class Visitor {

        private final String ip;
        private volatile String cookie;

        Visitor(String ip) {
            this.ip = ip;
        }

        HttpResponse<String> send(String path, String body, String token) throws Exception {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path))
                    .header("X-Forwarded-For", ip)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
            if (cookie != null) request.header("Cookie", cookie);
            if (token != null) request.header("X-AntiBot-Token", token);
            HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            response.headers().firstValue("Set-Cookie").filter(v -> v.startsWith("angatu_ab="))
                    .ifPresent(v -> cookie = v.substring(0, v.indexOf(';')));
            return response;
        }

        HttpResponse<String> post(String path, String body, String token) throws Exception {
            return send(path, body, token);
        }

        JsonObject challenge(String action) throws Exception {
            return json(send("/antibot/v1/challenge", "{\"action\":\"" + action + "\"}", null));
        }

        HttpResponse<String> solve(JsonObject challenge, JsonArray solutions, boolean confirmed) throws Exception {
            JsonObject body = new JsonObject();
            body.add("challenge", challenge.get("challenge"));
            body.add("solutions", solutions);
            body.addProperty("confirmed", confirmed);
            body.addProperty("interactions", 3);
            return send("/antibot/v1/solve", body.toString(), null);
        }

        String proof(String action) throws Exception {
            return complete(challenge(action), new boolean[1]);
        }

        // Whether the server asked this visitor for the checkbox on the way to the proof.
        boolean proofAsking(String action) throws Exception {
            boolean[] asked = new boolean[1];
            assertNotNull(complete(challenge(action), asked));
            return asked[0];
        }

        private String complete(JsonObject challenge, boolean[] asked) throws Exception {
            for (int round = 0; round < 4; round++) {
                boolean confirm = challenge.get("confirm").getAsBoolean();
                asked[0] |= confirm;
                JsonArray work = work(challenge);
                if (confirm) Thread.sleep(AntiBotHttp.CONFIRM_WAIT_MS + 50);
                JsonObject answer = json(solve(challenge, work, confirm));
                if ("ok".equals(answer.get("status").getAsString())) return answer.get("token").getAsString();
                challenge = answer;
            }
            throw new AssertionError("no proof after four rounds");
        }
    }
}
