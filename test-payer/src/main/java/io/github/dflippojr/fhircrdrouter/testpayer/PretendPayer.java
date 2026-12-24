package io.github.dflippojr.fhircrdrouter.testpayer;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A payer for tests: a CDS Hooks server that answers with synthetic cards, goes wrong when told to, and remembers
 * what it was sent.
 *
 * <pre>{@code
 * try (PretendPayer payer = PretendPayer.start()) {
 *     payer.misbehaveOnce(Misbehaviour.status(503));
 *     // point the code under test at payer.baseUrl()
 * }
 * }</pre>
 *
 * <p>It listens on {@code 127.0.0.1} only, on a free port, over plain http. Until told otherwise it offers one
 * service for each CRD hook, with the hook's name as its id, and answers each hook call with one card. It issues a
 * token to any token request and checks no credential, so every kind of authentication works against it.
 *
 * <p>Misbehaviour applies to discovery and hook requests, never to token requests. Safe for use by several
 * threads. It writes no log.
 */
public final class PretendPayer implements AutoCloseable {

    private static final String SERVICES_PATH = "/cds-services";
    private static final String TOKEN_PATH = "/token";
    private static final String DEFAULT_ANSWER = """
            {"cards":[{"summary":"Synthetic card: no prior authorization needed","indicator":"info",\
            "source":{"label":"Pretend payer"}}]}""";
    private static final Reply NOT_FOUND = new Reply(404, "{\"error\":\"not found\"}");

    private final HttpServer server;
    private final ExecutorService threads = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "pretend-payer");
        thread.setDaemon(true);
        return thread;
    });
    private final CountDownLatch closed = new CountDownLatch(1);

    // Everything below is guarded by this object's lock.
    private final Map<String, Service> services = new LinkedHashMap<>();
    /** The answers still to give for a service id. The last one stays. */
    private final Map<String, Deque<String>> answers = new HashMap<>();
    private final List<ReceivedRequest> received = new ArrayList<>();
    private final Deque<Misbehaviour> once = new ArrayDeque<>();
    private Misbehaviour standing;
    /** Every bearer token issued or seen, and those of them that have expired. */
    private final Set<String> knownTokens = new HashSet<>();
    private final Set<String> expiredTokens = new HashSet<>();
    private int tokensIssued;

    private PretendPayer() {
        Stream.of("appointment-book", "encounter-discharge", "encounter-start", "order-dispatch", "order-select",
                "order-sign").forEach(hook -> services.put(hook, new Service(hook, hook, "Synthetic " + hook + " service")));
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(threads);
        server.createContext("/", this::handle);
        server.start();
    }

    /** Starts a payer on a free loopback port. Close it to stop it. */
    public static PretendPayer start() {
        return new PretendPayer();
    }

    /** The {@code baseUrl} to give a connection record: {@code http://127.0.0.1:<port>}, with no slash at the end. */
    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** The {@code tokenEndpoint} to give an OAuth2 connection record. Every request to it gets a new token. */
    public String tokenUrl() {
        return baseUrl() + TOKEN_PATH;
    }

    /** Goes wrong this way on every discovery and hook request from now on, until {@link #behave()}. */
    public synchronized PretendPayer misbehave(Misbehaviour misbehaviour) {
        standing = Objects.requireNonNull(misbehaviour, "misbehaviour");
        return this;
    }

    /**
     * Goes wrong this way on the next discovery or hook request only, so a second try gets a different answer.
     * Several calls line up, one request each, and go before {@link #misbehave}.
     */
    public synchronized PretendPayer misbehaveOnce(Misbehaviour misbehaviour) {
        once.add(Objects.requireNonNull(misbehaviour, "misbehaviour"));
        return this;
    }

    /** Ends all misbehaviour, expired tokens included. The service list and the answers stay as they are. */
    public synchronized PretendPayer behave() {
        standing = null;
        once.clear();
        expiredTokens.clear();
        return this;
    }

    /**
     * Expires every bearer token this payer has issued or been sent so far: a request that carries one gets 401. A
     * token fetched after this call works, so a client that fetches a new one recovers.
     */
    public synchronized PretendPayer expireTokens() {
        expiredTokens.addAll(knownTokens);
        return this;
    }

    /**
     * Offers exactly these services from now on. A hook call to one that is gone gets 404. A service that stays
     * keeps its answers.
     */
    public synchronized PretendPayer changeServices(Service... offered) {
        Map<String, Service> next = new LinkedHashMap<>();
        for (Service service : offered) {
            if (next.put(service.id(), service) != null) {
                throw new IllegalArgumentException("two services with id " + service.id());
            }
        }
        services.clear();
        services.putAll(next);
        answers.keySet().retainAll(next.keySet());
        return this;
    }

    /**
     * Answers calls to {@code serviceId} with these bodies: the first call gets the first, the second call the
     * second, and so on. The last one is repeated. A body is sent as it is, valid or not. A request that gets a
     * misbehaviour's own reply instead does not use up a turn.
     *
     * @throws IllegalArgumentException if the payer does not offer {@code serviceId}, or no body is given
     */
    public synchronized PretendPayer answer(String serviceId, String... bodies) {
        if (!services.containsKey(serviceId)) {
            throw new IllegalArgumentException("no service " + serviceId + "; offered: " + services.keySet());
        }
        if (bodies.length == 0) {
            throw new IllegalArgumentException("give at least one body");
        }
        answers.put(serviceId, new ArrayDeque<>(List.of(bodies)));
        return this;
    }

    /** Every request so far, in the order they arrived, token requests and unknown paths included. */
    public synchronized List<ReceivedRequest> received() {
        return List.copyOf(received);
    }

    /** The discovery requests so far. */
    public List<ReceivedRequest> discoveryRequests() {
        return receivedAt(SERVICES_PATH);
    }

    /** The hook calls so far, to any service. */
    public List<ReceivedRequest> hookRequests() {
        return received().stream().filter(request -> request.path().startsWith(SERVICES_PATH + "/")).toList();
    }

    /** The token requests so far. */
    public List<ReceivedRequest> tokenRequests() {
        return receivedAt(TOKEN_PATH);
    }

    private List<ReceivedRequest> receivedAt(String path) {
        return received().stream().filter(request -> request.path().equals(path)).toList();
    }

    /** Stops the server and drops open connections, without waiting for a slow answer. */
    @Override
    public void close() {
        closed.countDown();
        server.stop(0);
        threads.shutdownNow();
    }

    /** The address and the number of requests: nothing that was in one. */
    @Override
    public String toString() {
        return "PretendPayer[" + baseUrl() + ", " + received().size() + " requests]";
    }

    private void handle(HttpExchange exchange) {
        // Closing also drops the connection when an answer was cut short.
        try (exchange) {
            ReceivedRequest request = new ReceivedRequest(exchange.getRequestMethod(),
                    exchange.getRequestURI().getRawPath(), exchange.getRequestURI().getRawQuery(),
                    exchange.getRequestHeaders(),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            Misbehaviour misbehaviour = accept(request);
            if (misbehaviour == null) {
                normalReply(request).send(exchange);
            } else {
                misbehaviour.send(exchange, () -> normalReply(request), closed);
            }
        } catch (IOException e) {
            // The caller hung up, which is what it should do with an answer it does not want.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Records the request and takes the misbehaviour it gets, or {@code null} for none. */
    private synchronized Misbehaviour accept(ReceivedRequest request) {
        received.add(request);
        if (!request.path().equals(SERVICES_PATH) && !request.path().startsWith(SERVICES_PATH + "/")) {
            return null;
        }
        String token = bearerToken(request);
        if (token != null) {
            knownTokens.add(token);
        }
        return once.isEmpty() ? standing : once.remove();
    }

    private synchronized Reply normalReply(ReceivedRequest request) {
        String path = request.path();
        if (path.equals(TOKEN_PATH)) {
            return request.method().equals("POST") ? issueToken() : new Reply(405, "{\"error\":\"use POST\"}");
        }
        String serviceId = path.startsWith(SERVICES_PATH + "/")
                ? decode(path.substring(SERVICES_PATH.length() + 1)) : null;
        if (serviceId == null && !path.equals(SERVICES_PATH)) {
            return NOT_FOUND;
        }
        String token = bearerToken(request);
        if (token != null && expiredTokens.contains(token)) {
            return Reply.unauthorized("The access token expired");
        }
        // CDS Hooks 2.0: discovery is a GET, a hook call is a POST (https://cds-hooks.hl7.org/2.0/#discovery).
        String expected = serviceId == null ? "GET" : "POST";
        if (!request.method().equals(expected)) {
            return new Reply(405, "{\"error\":\"use " + expected + "\"}");
        }
        if (serviceId == null) {
            return new Reply(200, services.values().stream().map(Service::toJson)
                    .collect(Collectors.joining(",", "{\"services\":[", "]}")));
        }
        return services.containsKey(serviceId) ? new Reply(200, nextAnswer(serviceId)) : NOT_FOUND;
    }

    private String nextAnswer(String serviceId) {
        Deque<String> left = answers.get(serviceId);
        if (left == null) {
            return DEFAULT_ANSWER;
        }
        return left.size() > 1 ? left.remove() : left.element();
    }

    private Reply issueToken() {
        String token = "synthetic-token-" + ++tokensIssued;
        knownTokens.add(token);
        return new Reply(200, "{\"access_token\":\"" + token + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}");
    }

    private static String bearerToken(ReceivedRequest request) {
        String authorization = request.authorization();
        return authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)
                ? authorization.substring(7) : null;
    }

    /** A percent-encoded path segment as text. In a path, unlike in a form, a plus sign is a plus sign. */
    private static String decode(String segment) {
        return URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8);
    }
}
