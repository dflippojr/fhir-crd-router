package io.github.dflippojr.fhircrdrouter.client.auth;

import io.github.dflippojr.fhircrdrouter.client.CdsHooksClient;
import io.github.dflippojr.fhircrdrouter.client.PayerExchangeListener;
import io.github.dflippojr.fhircrdrouter.client.internal.EhrRedaction;
import io.github.dflippojr.fhircrdrouter.client.testsupport.LoopbackPayer;
import io.github.dflippojr.fhircrdrouter.client.testsupport.LoopbackPayer.Reply;
import io.github.dflippojr.fhircrdrouter.client.testsupport.TestRecords;
import io.github.dflippojr.fhircrdrouter.core.ConnectionRecord;
import io.github.dflippojr.fhircrdrouter.core.CredentialProvider;
import io.github.dflippojr.fhircrdrouter.core.RouterException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whatever ends a shared token fetch, every call waiting for it ends too (#284). Java checks declared exceptions
 * only at compile time: Kotlin, Groovy and Lombok's {@code @SneakyThrows} throw a checked one from a method that
 * declares none. Every wait here is bounded, and no test depends on a sleep.
 */
class SharedFetchFailureTest {

    private static final long BOUND_SECONDS = 10;
    private static final String SECRET = "SyntheticSecret284";
    private static final String EHR_TOKEN = "SyntheticEhrToken284";

    private final LoopbackPayer payer = new LoopbackPayer();
    private final AtomicInteger tokenRequests = new AtomicInteger();
    private final ConnectionRecord record = TestRecords.oauth2(payer).build();
    private final OAuth2TokenClient tokens = new OAuth2TokenClient(HttpClient.newHttpClient(),
            Duration.ofSeconds(BOUND_SECONDS), PayerExchangeListener.NOOP);

    SharedFetchFailureTest() {
        payer.on("/token", request -> new Reply(200,
                "{\"access_token\":\"token-" + tokenRequests.incrementAndGet() + "\",\"expires_in\":300}"));
        payer.on("/cds-services", new Reply(200, "{\"services\":[]}"));
    }

    @AfterEach
    void stop() {
        payer.close();
    }

    /** Each kind of throwable, and what a provider's own {@code CompletableFuture.join} may throw. */
    static Stream<Throwable> failures() {
        return Stream.of(new IOException("synthetic"), new InterruptedException("synthetic"),
                new Exception("synthetic"), new Throwable("synthetic"),
                new IllegalStateException("synthetic"), new AssertionError("synthetic"),
                new CompletionException(new IllegalStateException("synthetic")),
                new CompletionException("synthetic", null));
    }

    /** Both calls get the very exception the secret's supplier threw, and the waiter's next call fetches anew. */
    @ParameterizedTest
    @MethodSource("failures")
    void everyFailureEndsBothCalls(Throwable thrown) throws Exception {
        CompletableFuture<String> afterwards = new CompletableFuture<>();

        Outcome outcome = share(EhrRedaction.NONE, thrown, () -> {
            try {
                return tokens.fetchAccessToken(record, SECRET);
            } catch (Throwable t) {
                complete(afterwards, () -> tokens.fetchAccessToken(record, SECRET));
                throw t;
            }
        });

        assertSame(thrown, outcome.fetcher());
        assertSame(thrown, outcome.waiter());
        assertEquals("token-1", afterwards.get(BOUND_SECONDS, TimeUnit.SECONDS));
        assertEquals(1, tokenRequests.get());
    }

    /**
     * The same through the client, whose credential provider is the code that throws. Both calls get the same
     * read failure, which has the provider's exception as its cause and does not copy its text.
     */
    @Test
    void providerFailureEndsBothPayerCalls() throws Exception {
        IOException thrown = new IOException("cannot parse " + SECRET);
        CountDownLatch fetching = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean fails = new AtomicBoolean(true);
        CdsHooksClient client = new CdsHooksClient(HttpClient.newHttpClient(), new SecretReader(() -> {
            if (fails.get()) {
                fetching.countDown();
                await(release);
                throw undeclared(thrown);
            }
            return SECRET;
        }), null, Duration.ofSeconds(BOUND_SECONDS), Duration.ofSeconds(BOUND_SECONDS), PayerExchangeListener.NOOP);

        Outcome outcome = share(fetching, release, () -> client.discoverServices(record),
                () -> client.discoverServices(record));

        for (Throwable seen : List.of(outcome.fetcher(), outcome.waiter())) {
            RouterException failure = assertInstanceOf(RouterException.class, seen);
            assertEquals("Failed to read credential for ref=" + record.credentialRef() + " (payerId="
                    + record.payerId() + ")", failure.getMessage());
            assertSame(thrown, failure.getCause());
        }
        fails.set(false);
        assertEquals(List.of(), client.discoverServices(record));
        assertEquals(1, tokenRequests.get());
    }

    static Stream<Throwable> undeclaredFailures() {
        return Stream.of(new IOException("saw " + EHR_TOKEN), new Exception("saw " + EHR_TOKEN),
                new Throwable("saw " + EHR_TOKEN));
    }

    /** The waiter may be another EHR's call, so it is not shown the fetching call's token (#164). */
    @ParameterizedTest
    @MethodSource("undeclaredFailures")
    void waiterNeverSeesTheOtherEhrToken(Throwable thrown) throws Exception {
        Outcome outcome = share(EhrRedaction.of(EHR_TOKEN), thrown, () -> tokens.fetchAccessToken(record, SECRET));

        RouterException waiter = assertInstanceOf(RouterException.class, outcome.waiter());
        assertEquals("Token fetch for payerId=" + record.payerId() + " failed: " + thrown.getClass().getName(),
                waiter.getMessage());
        assertFalse(printed(waiter).contains(EHR_TOKEN), printed(waiter));
    }

    /** An {@link Error} stays one of the same class, without the fetching call's token. */
    @Test
    void waiterGetsAFreshCopyOfAnError() throws Exception {
        Outcome outcome = share(EhrRedaction.of(EHR_TOKEN), new NoClassDefFoundError("saw " + EHR_TOKEN),
                () -> tokens.fetchAccessToken(record, SECRET));

        assertEquals(NoClassDefFoundError.class, outcome.waiter().getClass());
        assertFalse(printed(outcome.waiter()).contains(EHR_TOKEN), printed(outcome.waiter()));
    }

    /** Redacting a failure reads its message, which is the provider's code too and can throw. */
    @Test
    void failureThatCannotBeReadEndsBothCalls() throws Exception {
        IllegalArgumentException unreadable = new IllegalArgumentException("no message");

        Outcome outcome = share(EhrRedaction.of(EHR_TOKEN), new RuntimeException() {
            @Override
            public String getMessage() {
                throw unreadable;
            }
        }, () -> tokens.fetchAccessToken(record, SECRET));

        assertSame(unreadable, outcome.fetcher());
        RouterException waiter = assertInstanceOf(RouterException.class, outcome.waiter());
        assertEquals("Token fetch for payerId=" + record.payerId() + " failed", waiter.getMessage());
        assertNull(waiter.getCause());
        assertEquals("token-1", tokens.fetchAccessToken(record, SECRET));
    }

    /** What each of the two calls threw. */
    private record Outcome(Throwable fetcher, Throwable waiter) { }

    /** Fails a fetch made under {@code context} with {@code thrown}, once {@code waiting} waits for it. */
    private Outcome share(EhrRedaction context, Throwable thrown, Callable<?> waiting) throws Exception {
        CountDownLatch fetching = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Supplier<String> failing = () -> {
            fetching.countDown();
            await(release);
            throw undeclared(thrown);
        };
        return share(fetching, release, () -> {
            try (EhrRedaction.Scope ignored = context.open()) {
                return tokens.fetchAccessToken(HttpClient.newHttpClient(), record, failing);
            }
        }, waiting);
    }

    private static Outcome share(CountDownLatch fetching, CountDownLatch release, Callable<?> fetch,
                                 Callable<?> waiting) throws Exception {
        CompletableFuture<Object> fetcher = new CompletableFuture<>();
        CompletableFuture<Object> waiter = new CompletableFuture<>();
        try {
            complete(fetcher, fetch);
            await(fetching);
            awaitParked(complete(waiter, waiting));
        } finally {
            release.countDown();
        }
        return new Outcome(failureOf(fetcher, "the call that ran the fetch"), failureOf(waiter, "the waiting call"));
    }

    private static Throwable failureOf(CompletableFuture<?> call, String name) throws Exception {
        try {
            return call.handle((value, thrown) -> thrown).get(BOUND_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new AssertionError(name + " never ended", e);
        }
    }

    /** Runs {@code call} on a new daemon thread, so a hang fails the test and does not outlive the run. */
    private static <T> Thread complete(CompletableFuture<T> result, Callable<? extends T> call) {
        Thread thread = new Thread(() -> {
            try {
                result.complete(call.call());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        }, "shared-fetch-failure-test");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /** Returns once {@code thread} waits, without a time limit, for another thread's fetch. */
    private static void awaitParked(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(BOUND_SECONDS);
        while (thread.getState() != Thread.State.WAITING || Arrays.stream(thread.getStackTrace())
                .noneMatch(frame -> frame.getClassName().equals(CompletableFuture.class.getName())
                        && frame.getMethodName().equals("join"))) {
            assertTrue(System.nanoTime() < deadline, "thread never waited for the token fetch");
            LockSupport.parkNanos(100_000);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(BOUND_SECONDS, TimeUnit.SECONDS), "latch not released");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Throws {@code t} without declaring it: the cast is erased, so nothing checks it at run time. */
    @SuppressWarnings("unchecked")
    private static <E extends Throwable> E undeclared(Throwable t) throws E {
        throw (E) t;
    }

    private static String printed(Throwable error) {
        StringWriter out = new StringWriter();
        error.printStackTrace(new PrintWriter(out));
        return out.toString();
    }

    /** A provider that only reads. */
    private record SecretReader(Supplier<String> secret) implements CredentialProvider {
        @Override
        public Optional<String> resolve(String credentialRef) {
            return Optional.of(secret.get());
        }

        @Override
        public void put(String credentialRef, String secretValue) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void remove(String credentialRef) {
            throw new UnsupportedOperationException();
        }
    }
}
