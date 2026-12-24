package io.github.dflippojr.fhircrdrouter.testpayer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The pretend payer seen by a plain HTTP client. What the client SDK makes of it is tested in client-sdk. */
class PretendPayerTest {

    private final PretendPayer payer = PretendPayer.start();
    private final HttpClient http = HttpClient.newHttpClient();

    @AfterEach
    void stop() {
        payer.close();
    }

    @Test
    void offersEveryCrdHookAndAnswersEachWithACard() throws Exception {
        String catalog = get("/cds-services").body();

        for (String hook : List.of("appointment-book", "encounter-discharge", "encounter-start", "order-dispatch",
                "order-select", "order-sign")) {
            assertTrue(catalog.contains("\"hook\":\"" + hook + "\""), catalog);
            HttpResponse<String> answer = post("/cds-services/" + hook, "{}");
            assertEquals(200, answer.statusCode());
            assertEquals("application/json", answer.headers().firstValue("Content-Type").orElseThrow());
            assertTrue(answer.body().startsWith("{\"cards\":[{\"summary\":\"Synthetic card"), answer.body());
        }
    }

    @Test
    void listensOnTheLoopbackAddressOnly() throws Exception {
        URI base = URI.create(payer.baseUrl());
        assertEquals("127.0.0.1", base.getHost());

        List<InetAddress> others = new ArrayList<>();
        for (NetworkInterface network : NetworkInterface.networkInterfaces().toList()) {
            network.inetAddresses().filter(address -> !address.isLoopbackAddress()).forEach(others::add);
        }
        for (InetAddress address : others) {
            assertThrows(IOException.class, () -> {
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress(address, base.getPort()), 2000);
                }
            }, "reachable on " + address);
        }
    }

    @Test
    void twoPayersRunSideBySideAndAClosedOneIsGone() throws Exception {
        PretendPayer other = PretendPayer.start();
        assertNotEquals(payer.baseUrl(), other.baseUrl());

        other.close();
        other.close();

        assertThrows(ConnectException.class, () -> http.send(
                HttpRequest.newBuilder(URI.create(other.baseUrl())).build(), HttpResponse.BodyHandlers.ofString()));
        assertEquals(200, get("/cds-services").statusCode());
    }

    @Test
    void closeDoesNotWaitForASlowAnswer() throws Exception {
        payer.misbehave(Misbehaviour.slow(Duration.ofMinutes(5)));
        CompletableFuture<HttpResponse<String>> call = http.sendAsync(request("/cds-services").build(),
                HttpResponse.BodyHandlers.ofString());
        while (payer.received().isEmpty()) {
            Thread.sleep(5);
        }

        payer.close();

        CompletionException failure = assertThrows(CompletionException.class,
                () -> call.orTimeout(30, TimeUnit.SECONDS).join());
        assertInstanceOf(IOException.class, failure.getCause());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/nowhere", "/cds-servicesx", "/cds-services/", "/cds-services/no-such-service",
            "/cds-services/order-sign/more"})
    void aPathItDoesNotKnowIsNotFound(String path) throws Exception {
        assertEquals(404, post(path, "{}").statusCode());
        assertEquals(List.of(path), payer.received().stream().map(ReceivedRequest::path).toList());
    }

    @Test
    void theWrongMethodIsRefused() throws Exception {
        assertEquals(405, post("/cds-services", "{}").statusCode());
        assertEquals(405, get("/cds-services/order-sign").statusCode());
        assertEquals(405, get("/token").statusCode());
    }

    @Test
    void changedServicesReplaceTheOldOnesAndKeepTheAnswersOfThoseThatStay() throws Exception {
        payer.answer("order-sign", "{\"cards\":[]}");

        payer.changeServices(new Service("order-sign", "order-sign", "Stays"),
                new Service("a b/c+d", "order-dispatch", "Say \"hi\" \\ \n", Map.of("patient", "Patient/{{x}}")));

        assertEquals("{\"services\":[{\"id\":\"order-sign\",\"hook\":\"order-sign\",\"description\":\"Stays\"},"
                + "{\"id\":\"a b/c+d\",\"hook\":\"order-dispatch\",\"description\":\"Say \\\"hi\\\" \\\\ \\u000a\","
                + "\"prefetch\":{\"patient\":\"Patient/{{x}}\"}}]}", get("/cds-services").body());
        assertEquals("{\"cards\":[]}", post("/cds-services/order-sign", "{}").body());
        assertEquals(200, post("/cds-services/a%20b%2Fc+d", "{}").statusCode());
        assertEquals(404, post("/cds-services/order-select", "{}").statusCode());

        payer.changeServices();
        assertEquals("{\"services\":[]}", get("/cds-services").body());
    }

    @Test
    void answersComeInTurnAndTheLastOneRepeats() throws Exception {
        payer.answer("order-sign", "first", "second").misbehaveOnce(Misbehaviour.status(500));

        List<String> bodies = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            bodies.add(post("/cds-services/order-sign", "{}").body());
        }

        assertEquals(List.of("{\"error\":\"pretend payer answers 500\"}", "first", "second", "second"), bodies);
    }

    @Test
    void oneTimeMisbehavioursLineUpBeforeTheStandingOne() throws Exception {
        payer.misbehave(Misbehaviour.status(500)).misbehaveOnce(Misbehaviour.status(502))
                .misbehaveOnce(Misbehaviour.status(503));

        assertEquals(502, get("/cds-services").statusCode());
        assertEquals(payer.baseUrl() + "/token", payer.tokenUrl());
        assertEquals(200, post("/token", "").statusCode(), "a token request takes no misbehaviour");
        assertEquals(503, get("/cds-services").statusCode());
        assertEquals(500, get("/cds-services").statusCode());
        assertEquals(500, get("/cds-services").statusCode());

        payer.misbehaveOnce(Misbehaviour.status(502)).expireTokens().behave();
        assertEquals(200, get("/cds-services").statusCode());
    }

    @Test
    void expiredTokensAreTheOnesIssuedOrSeenBefore() throws Exception {
        assertTrue(post("/token", "").body().contains("\"synthetic-token-1\""));
        assertEquals(200, getWith("Bearer own-key").statusCode());
        assertEquals(200, getWith("Basic abc").statusCode());

        payer.expireTokens();

        HttpResponse<String> refused = getWith("Bearer synthetic-token-1");
        assertEquals(401, refused.statusCode());
        assertEquals("Bearer error=\"invalid_token\", error_description=\"The access token expired\"",
                refused.headers().firstValue("WWW-Authenticate").orElseThrow());
        assertEquals(401, getWith("bearer own-key").statusCode());
        assertEquals(200, getWith("Basic abc").statusCode());
        assertTrue(post("/token", "").body().contains("\"synthetic-token-2\""));
        assertEquals(200, getWith("Bearer synthetic-token-2").statusCode());

        payer.behave();
        assertEquals(200, getWith("Bearer synthetic-token-1").statusCode());
    }

    @Test
    void recordsWhatWasSentAndPrintsNoneOfItsValues() throws Exception {
        String body = "{\"fhirAuthorization\":{\"access_token\":\"ehr-secret\"}}";
        http.send(request("/cds-services/order-sign?key=query-secret").header("Authorization", "Bearer header-secret")
                .header("X-Api-Key", "other-secret").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        post("/token", "client_secret=token-secret");
        get("/cds-services");

        ReceivedRequest hook = payer.hookRequests().get(0);
        assertEquals("POST", hook.method());
        assertEquals("/cds-services/order-sign", hook.path());
        assertEquals("key=query-secret", hook.query());
        assertEquals("Bearer header-secret", hook.authorization());
        assertEquals("other-secret", hook.header("x-api-key"));
        assertTrue(hook.headerNames().contains("X-api-key"), hook.headerNames().toString());
        assertNull(hook.header("X-Not-Sent"));
        assertEquals(body, hook.body());
        assertEquals("client_secret=token-secret", payer.tokenRequests().get(0).body());
        assertEquals(1, payer.discoveryRequests().size());
        assertNull(payer.discoveryRequests().get(0).query());
        assertEquals(3, payer.received().size());

        String printed = payer + " " + payer.received() + " " + hook.headerNames();
        assertFalse(printed.contains("secret"), printed);
        assertTrue(printed.contains("POST /cds-services/order-sign?(query left out) headers=["), printed);
        assertTrue(printed.contains("body=" + body.length() + " chars"), printed);
        assertEquals("PretendPayer[" + payer.baseUrl() + ", 3 requests]", payer.toString());
    }

    @Test
    void eachWrongAnswerLooksOnTheWireAsItShould() throws Exception {
        payer.misbehaveOnce(Misbehaviour.notJson()).misbehaveOnce(Misbehaviour.retryAfter(429, Duration.ofSeconds(7)))
                .misbehaveOnce(Misbehaviour.refuseToken()).misbehaveOnce(Misbehaviour.redirect("http://127.0.0.1:1/x"));

        HttpResponse<String> html = get("/cds-services");
        assertEquals(200, html.statusCode());
        assertEquals("text/html", html.headers().firstValue("Content-Type").orElseThrow());
        HttpResponse<String> throttled = get("/cds-services");
        assertEquals(429, throttled.statusCode());
        assertEquals("7", throttled.headers().firstValue("Retry-After").orElseThrow());
        HttpResponse<String> refused = get("/cds-services");
        assertEquals(401, refused.statusCode());
        assertEquals("Bearer error=\"invalid_token\", error_description=\"The access token was refused\"",
                refused.headers().firstValue("WWW-Authenticate").orElseThrow());
        HttpResponse<String> redirect = get("/cds-services");
        assertEquals(307, redirect.statusCode());
        assertEquals("http://127.0.0.1:1/x", redirect.headers().firstValue("Location").orElseThrow());
    }

    @Test
    void aCutOffAnswerStopsHalfwayThroughTheLengthItAnnounced() throws Exception {
        String normal = get("/cds-services").body();
        payer.misbehave(Misbehaviour.cutOff());

        URI base = URI.create(payer.baseUrl());
        String sent;
        try (Socket socket = new Socket(base.getHost(), base.getPort())) {
            socket.setSoTimeout(30_000);
            socket.getOutputStream().write("GET /cds-services HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            sent = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }

        assertTrue(sent.toLowerCase(Locale.ROOT).contains("content-length: " + normal.length() + "\r\n"), sent);
        assertEquals(normal.substring(0, normal.length() / 2), sent.substring(sent.indexOf("\r\n\r\n") + 4));
    }

    @Test
    void aTooLargeAnswerIsAsLongAsAskedAndStillTheSameJson() throws Exception {
        String normal = get("/cds-services").body();
        payer.misbehave(Misbehaviour.tooLarge(200_000));

        String large = get("/cds-services").body();

        assertEquals(200_000, large.length());
        assertEquals(normal, large.stripLeading());
    }

    @Test
    void aStatusWithoutABodyHasNone() throws Exception {
        payer.misbehave(Misbehaviour.status(204));

        assertEquals("", get("/cds-services").body());
    }

    @Test
    void aBodyAlreadyLongerThanAskedIsSentWhole() throws Exception {
        String normal = get("/cds-services").body();
        payer.misbehave(Misbehaviour.tooLarge(1));

        assertEquals(normal, get("/cds-services").body());
    }

    @Test
    void misbehaviourSaysWhatItIsWithoutTheRedirectTarget() {
        assertEquals("[slow(PT1S), cutOff(), tooLarge(9), notJson(), status(500), retryAfter(429, PT2S), "
                + "refuseToken(), redirect]", List.of(Misbehaviour.slow(Duration.ofSeconds(1)), Misbehaviour.cutOff(),
                Misbehaviour.tooLarge(9), Misbehaviour.notJson(), Misbehaviour.status(500),
                Misbehaviour.retryAfter(429, Duration.ofSeconds(2)), Misbehaviour.refuseToken(),
                Misbehaviour.redirect("http://127.0.0.1:1/?code=secret")).toString());
    }

    @Test
    void aSettingThatCannotWorkIsRefusedAtOnce() {
        Duration negative = Duration.ofSeconds(-1);
        assertThrows(IllegalArgumentException.class, () -> Misbehaviour.slow(negative));
        assertThrows(IllegalArgumentException.class, () -> Misbehaviour.retryAfter(429, negative));
        Duration fraction = Duration.ofMillis(1500);
        assertThrows(IllegalArgumentException.class, () -> Misbehaviour.retryAfter(429, fraction));
        assertThrows(IllegalArgumentException.class, () -> Misbehaviour.tooLarge(0));
        assertThrows(IllegalArgumentException.class, () -> Misbehaviour.status(199));
        assertThrows(IllegalArgumentException.class, () -> Misbehaviour.status(600));
        assertThrows(NullPointerException.class, () -> Misbehaviour.redirect(null));
        assertThrows(NullPointerException.class, () -> payer.misbehave(null));
        assertThrows(NullPointerException.class, () -> payer.misbehaveOnce(null));
        assertThrows(IllegalArgumentException.class, () -> payer.answer("no-such-service", "{}"));
        assertThrows(IllegalArgumentException.class, () -> payer.answer("order-sign"));
        Service service = new Service("same", "order-sign", "d");
        assertThrows(IllegalArgumentException.class, () -> payer.changeServices(service, service));
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(payer.baseUrl() + path)).timeout(Duration.ofSeconds(30));
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(request(path).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> getWith(String authorization) throws Exception {
        return http.send(request("/cds-services").header("Authorization", authorization).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return http.send(request(path).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
