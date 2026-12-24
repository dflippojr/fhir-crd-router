package io.github.dflippojr.fhircrdrouter.client;

import io.github.dflippojr.fhircrdrouter.client.auth.OAuth2TokenClient;
import io.github.dflippojr.fhircrdrouter.client.testsupport.LoopbackPayer;
import io.github.dflippojr.fhircrdrouter.client.testsupport.LoopbackPayer.Reply;
import io.github.dflippojr.fhircrdrouter.client.testsupport.TestKeys;
import io.github.dflippojr.fhircrdrouter.client.testsupport.TestRecords;
import io.github.dflippojr.fhircrdrouter.core.AuthType;
import io.github.dflippojr.fhircrdrouter.core.ConnectionRecord;
import io.github.dflippojr.fhircrdrouter.core.CredentialProvider;
import io.github.dflippojr.fhircrdrouter.core.RouterException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * No thread waits for a token fetch that cannot finish until that thread returns (#267). User code runs inside
 * a fetch in two places, the {@link PayerExchangeListener} and the {@link CredentialProvider}; each is tried
 * with a nested call here. Every wait is bounded, and no test depends on a sleep.
 */
class NestedTokenFetchTest {

    private static final Duration BOUND = Duration.ofSeconds(10);
    private static final String SECRET = "SyntheticSecret267";
    private static final String SERVICE = "order-sign-crd";
    private static final CdsHookRequest REQUEST = new CdsHookRequest("order-sign", "instance-1", Map.of(), Map.of());
    private static final String NESTED_CALL = "called the client during a token fetch";

    /** Where the SDK runs user code while it is fetching a token. */
    enum Callback { LISTENER, CREDENTIAL_PROVIDER }

    /** A public call that uses the shared token. */
    enum Call {
        DISCOVER, DISCOVER_RAW, HOOK, HOOK_RAW;

        void on(CdsHooksClient client, ConnectionRecord record) {
            switch (this) {
                case DISCOVER -> client.discoverServices(record);
                case DISCOVER_RAW -> client.discoverServicesRaw(record);
                case HOOK -> client.callHook(record, SERVICE, REQUEST);
                case HOOK_RAW -> client.callHookRaw(record, SERVICE, REQUEST);
            }
        }
    }

    private final LoopbackPayer payer = new LoopbackPayer();
    private final AtomicInteger tokenRequests = new AtomicInteger();

    NestedTokenFetchTest() {
        payer.on("/token", request -> token(tokenRequests.incrementAndGet()));
        payer.on("/cds-services", new Reply(200, "{\"services\":[]}"));
        payer.on("/cds-services/" + SERVICE, new Reply(200, "{\"cards\":[]}"));
    }

    @AfterEach
    void stop() {
        payer.close();
    }

    @Test
    void aListenerThatCallsTheClientDuringATokenExchangeDoesNotHang() throws Exception {
        ConnectionRecord record = TestRecords.oauth2(payer).build();
        AtomicReference<CdsHooksClient> client = new AtomicReference<>();
        AtomicReference<Throwable> nested = new AtomicReference<>();
        client.set(client(ref -> Optional.of(SECRET), onToken(exchange ->
                nested.set(outcome(() -> client.get().discoverServices(record))))));

        assertEquals(List.of(), assertTimeoutPreemptively(BOUND, () -> client.get().discoverServices(record)));

        assertNestedCallRefused(nested.get(), record);
        assertEquals(List.of(), inThread(() -> client.get().discoverServices(record)).get(10, TimeUnit.SECONDS));
        assertEquals(1, tokenRequests.get());
    }

    @Test
    void aCredentialProviderThatCallsTheClientWhileItsSecretIsReadDoesNotHang() throws Exception {
        ConnectionRecord record = TestRecords.oauth2(payer).build();
        AtomicReference<CdsHooksClient> client = new AtomicReference<>();
        AtomicBoolean callsClient = new AtomicBoolean(true);
        client.set(client(ref -> {
            if (callsClient.get()) {
                client.get().discoverServices(record);
            }
            return Optional.of(SECRET);
        }, PayerExchangeListener.NOOP));

        RouterException outer = assertTimeoutPreemptively(BOUND,
                () -> assertThrows(RouterException.class, () -> client.get().discoverServices(record)));

        assertEquals("Failed to read credential for ref=" + record.credentialRef() + " (payerId="
                + record.payerId() + ")", outer.getMessage());
        assertNestedCallRefused(outer.getCause(), record);
        assertEquals(0, tokenRequests.get());
        callsClient.set(false);
        assertEquals(List.of(), inThread(() -> client.get().discoverServices(record)).get(10, TimeUnit.SECONDS));
    }

    static Stream<Arguments> nestedCalls() {
        return Stream.of(Callback.values()).flatMap(callback -> Stream.of(Call.values()).flatMap(call ->
                Arrays.stream(AuthType.values()).filter(AuthType::usesOAuth2Token)
                        .map(authType -> Arguments.of(callback, call, authType))));
    }

    /** The class-level check: every callback that runs inside a fetch, with every call that can join one. */
    @ParameterizedTest
    @MethodSource("nestedCalls")
    void everyNestedCallEndsAndTheNextCallWorks(Callback callback, Call call, AuthType authType) throws Exception {
        ConnectionRecord record = TestRecords.forAuth(authType, payer).build();
        String secret = authType == AuthType.OAUTH2_PRIVATE_KEY_JWT
                ? TestKeys.privateKeyPem(TestKeys.rsa2048()) : SECRET;
        AtomicReference<CdsHooksClient> client = new AtomicReference<>();
        AtomicReference<Throwable> nested = new AtomicReference<>();
        Runnable callClient = () -> nested.compareAndSet(null, outcome(() -> {
            call.on(client.get(), record);
            return null;
        }));
        client.set(client(ref -> {
            if (callback == Callback.CREDENTIAL_PROVIDER) {
                callClient.run();
            }
            return Optional.of(secret);
        }, onToken(exchange -> {
            if (callback == Callback.LISTENER) {
                callClient.run();
            }
        })));

        assertTimeoutPreemptively(BOUND, () -> call.on(client.get(), record));

        assertNestedCallRefused(nested.get(), record);
        inThread(() -> {
            call.on(client.get(), record);
            return null;
        }).get(10, TimeUnit.SECONDS);
        assertEquals(1, tokenRequests.get());
    }

    /** A caller already waiting on the fetch gets its token, although the nested call fails. */
    @Test
    void aWaitingCallerStillGetsTheTokenWhenTheNestedCallIsRefused() throws Exception {
        ConnectionRecord record = TestRecords.oauth2(payer).build();
        AtomicReference<OAuth2TokenClient> tokens = new AtomicReference<>();
        AtomicReference<Throwable> nested = new AtomicReference<>();
        CompletableFuture<String> waiter = new CompletableFuture<>();
        tokens.set(tokenClient(onToken(exchange -> {
            awaitParkedOnAFetch(complete(waiter, () -> tokens.get().fetchAccessToken(record, SECRET)));
            nested.set(outcome(() -> tokens.get().fetchAccessToken(record, SECRET)));
        })));

        assertEquals("token-1", assertTimeoutPreemptively(BOUND, () -> tokens.get().fetchAccessToken(record, SECRET)));

        assertEquals("token-1", waiter.get(10, TimeUnit.SECONDS));
        assertNestedCallRefused(nested.get(), record);
        assertEquals(1, tokenRequests.get());
    }

    /**
     * After {@code invalidate} the key belongs to another thread's fetch. The first thread still runs its own,
     * detached fetch, but it may wait for the new one, which does not depend on it.
     */
    @Test
    void afterInvalidateANestedCallMayWaitForAnotherThreadsFetch() throws Exception {
        ConnectionRecord record = TestRecords.oauth2(payer).build();
        AtomicReference<OAuth2TokenClient> tokens = new AtomicReference<>();
        AtomicReference<Thread> first = new AtomicReference<>();
        AtomicReference<String> nested = new AtomicReference<>();
        CompletableFuture<String> second = new CompletableFuture<>();
        CountDownLatch secondSent = new CountDownLatch(1);
        payer.on("/token", request -> {
            int n = tokenRequests.incrementAndGet();
            if (n == 2) {
                secondSent.countDown();
                awaitParkedOnAFetch(first.get());
            }
            return token(n);
        });
        tokens.set(tokenClient(onToken(exchange -> {
            if (first.compareAndSet(null, Thread.currentThread())) {
                tokens.get().invalidate(record);
                complete(second, () -> tokens.get().fetchAccessToken(record, SECRET));
                await(secondSent);
                nested.set(tokens.get().fetchAccessToken(record, SECRET));
            }
        })));

        assertEquals("token-1", assertTimeoutPreemptively(BOUND, () -> tokens.get().fetchAccessToken(record, SECRET)));

        assertEquals("token-2", second.get(10, TimeUnit.SECONDS));
        assertEquals("token-2", nested.get());
        assertEquals(2, tokenRequests.get());
    }

    /** After {@code invalidate} a nested call starts a fetch of its own, and that one is not waited for either. */
    @Test
    void afterInvalidateANestedCallStillCannotWaitForItsOwnFetch() {
        ConnectionRecord record = TestRecords.oauth2(payer).build();
        AtomicReference<OAuth2TokenClient> tokens = new AtomicReference<>();
        AtomicReference<String> nested = new AtomicReference<>();
        AtomicReference<Throwable> innermost = new AtomicReference<>();
        AtomicInteger depth = new AtomicInteger();
        tokens.set(tokenClient(onToken(exchange -> {
            if (depth.incrementAndGet() == 1) {
                tokens.get().invalidate(record);
                nested.set(tokens.get().fetchAccessToken(record, SECRET));
            } else {
                innermost.set(outcome(() -> tokens.get().fetchAccessToken(record, SECRET)));
            }
        })));

        assertEquals("token-1", assertTimeoutPreemptively(BOUND, () -> tokens.get().fetchAccessToken(record, SECRET)));

        assertEquals("token-2", nested.get());
        assertNestedCallRefused(innermost.get(), record);
        assertEquals(2, tokenRequests.get());
    }

    /**
     * Two threads that each fetch one record's token and, from the listener, ask for the other's: each would
     * wait for the other, and so for itself. It makes no difference if the records are on separate clients.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void twoThreadsThatWouldWaitForEachOthersFetchDoNotHang(boolean sameClient) throws Exception {
        ConnectionRecord recordA = TestRecords.oauth2(payer).payerId("PAYER-A").clientId("client-a").build();
        ConnectionRecord recordB = TestRecords.oauth2(payer).payerId("PAYER-B").clientId("client-b").build();
        AtomicReference<OAuth2TokenClient> clientA = new AtomicReference<>();
        AtomicReference<OAuth2TokenClient> clientB = new AtomicReference<>();
        CyclicBarrier bothFetching = new CyclicBarrier(2);
        AtomicInteger refused = new AtomicInteger();
        PayerExchangeListener crossing = onToken(exchange -> {
            awaitBarrier(bothFetching);
            boolean fetchingA = exchange.payerId().equals("PAYER-A");
            Throwable nested = fetchingA
                    ? outcome(() -> clientB.get().fetchAccessToken(recordB, SECRET))
                    : outcome(() -> clientA.get().fetchAccessToken(recordA, SECRET));
            if (nested != null) {
                assertNestedCallRefused(nested, fetchingA ? recordB : recordA);
                refused.incrementAndGet();
            }
        });
        clientA.set(tokenClient(crossing));
        clientB.set(sameClient ? clientA.get() : tokenClient(crossing));

        CompletableFuture<String> a = inThread(() -> clientA.get().fetchAccessToken(recordA, SECRET));
        CompletableFuture<String> b = inThread(() -> clientB.get().fetchAccessToken(recordB, SECRET));

        assertTrue(a.get(10, TimeUnit.SECONDS).startsWith("token-"));
        assertTrue(b.get(10, TimeUnit.SECONDS).startsWith("token-"));
        // One refusal breaks the cycle; when both threads see it at once, both are refused.
        assertTrue(refused.get() >= 1, "refused=" + refused.get());
        assertEquals(2, tokenRequests.get());
    }

    /** The same over three threads, each asking for the next one's token, so a cycle has more than one link. */
    @Test
    void threeThreadsThatWouldWaitForEachOthersFetchDoNotHang() throws Exception {
        List<ConnectionRecord> records = Stream.of(0, 1, 2).map(i ->
                TestRecords.oauth2(payer).payerId("PAYER-" + i).clientId("client-" + i).build()).toList();
        AtomicReference<OAuth2TokenClient> tokens = new AtomicReference<>();
        CyclicBarrier allFetching = new CyclicBarrier(3);
        AtomicInteger refused = new AtomicInteger();
        tokens.set(tokenClient(onToken(exchange -> {
            awaitBarrier(allFetching);
            int own = Integer.parseInt(exchange.payerId().substring("PAYER-".length()));
            ConnectionRecord next = records.get((own + 1) % 3);
            Throwable nested = outcome(() -> tokens.get().fetchAccessToken(next, SECRET));
            if (nested != null) {
                assertNestedCallRefused(nested, next);
                refused.incrementAndGet();
            }
        })));

        List<CompletableFuture<String>> calls = records.stream()
                .map(record -> inThread(() -> tokens.get().fetchAccessToken(record, SECRET))).toList();

        for (CompletableFuture<String> call : calls) {
            assertTrue(call.get(10, TimeUnit.SECONDS).startsWith("token-"));
        }
        assertTrue(refused.get() >= 1, "refused=" + refused.get());
        assertEquals(3, tokenRequests.get());
    }

    /** Only a wait that could never end is refused: another record's fetch, on another thread, is still shared. */
    @Test
    void aNestedCallMayWaitForAnotherRecordsFetchOnAnotherThread() throws Exception {
        ConnectionRecord recordA = TestRecords.oauth2(payer).payerId("PAYER-A").build();
        ConnectionRecord recordB = TestRecords.oauth2(payer).payerId("PAYER-B")
                .tokenEndpoint(payer.url("/other-token")).build();
        AtomicReference<OAuth2TokenClient> tokens = new AtomicReference<>();
        AtomicReference<Thread> first = new AtomicReference<>();
        AtomicReference<String> nested = new AtomicReference<>();
        AtomicInteger otherRequests = new AtomicInteger();
        CountDownLatch otherSent = new CountDownLatch(1);
        CompletableFuture<String> other = new CompletableFuture<>();
        payer.on("/other-token", request -> {
            otherSent.countDown();
            awaitParkedOnAFetch(first.get());
            return token(100 + otherRequests.incrementAndGet());
        });
        tokens.set(tokenClient(onToken(exchange -> {
            if (exchange.payerId().equals("PAYER-A")) {
                first.set(Thread.currentThread());
                complete(other, () -> tokens.get().fetchAccessToken(recordB, SECRET));
                await(otherSent);
                nested.set(tokens.get().fetchAccessToken(recordB, SECRET));
            }
        })));

        assertEquals("token-1", assertTimeoutPreemptively(BOUND, () -> tokens.get().fetchAccessToken(recordA, SECRET)));

        assertEquals("token-101", other.get(10, TimeUnit.SECONDS));
        assertEquals("token-101", nested.get());
        assertEquals(1, otherRequests.get());
    }

    private static void assertNestedCallRefused(Throwable failure, ConnectionRecord record) {
        RouterException refused = assertInstanceOf(RouterException.class, failure);
        assertTrue(refused.getMessage().contains(NESTED_CALL), refused.getMessage());
        assertTrue(refused.getMessage().contains("payerId=" + record.payerId()), refused.getMessage());
        assertFalse(refused.toString().contains(SECRET), refused.toString());
        assertFalse(refused.toString().contains("token-"), refused.toString());
        assertNull(refused.getCause());
    }

    private static Reply token(int n) {
        return new Reply(200, "{\"access_token\":\"token-" + n + "\",\"expires_in\":300}");
    }

    private static CdsHooksClient client(SecretReader secrets, PayerExchangeListener listener) {
        return new CdsHooksClient(HttpClient.newHttpClient(), secrets, null, BOUND, BOUND, listener);
    }

    private static OAuth2TokenClient tokenClient(PayerExchangeListener listener) {
        return new OAuth2TokenClient(HttpClient.newHttpClient(), BOUND, listener);
    }

    /** A listener that runs {@code action} on TOKEN exchanges only. */
    private static PayerExchangeListener onToken(PayerExchangeListener action) {
        return exchange -> {
            if (exchange.phase() == PayerCallPhase.TOKEN) {
                action.onExchange(exchange);
            }
        };
    }

    /** What {@code call} threw, or null: a listener's own exception would be ignored. */
    private static Throwable outcome(Callable<?> call) {
        try {
            call.call();
            return null;
        } catch (Exception e) {
            return e;
        }
    }

    private static <T> CompletableFuture<T> inThread(Callable<T> call) {
        CompletableFuture<T> result = new CompletableFuture<>();
        complete(result, call);
        return result;
    }

    /** Runs {@code call} on a new daemon thread, so a hang fails the test and does not outlive the run. */
    private static <T> Thread complete(CompletableFuture<T> result, Callable<T> call) {
        Thread thread = new Thread(() -> {
            try {
                result.complete(call.call());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        }, "nested-token-fetch-test");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /** Returns once {@code thread} is parked waiting for another thread's token fetch. */
    private static void awaitParkedOnAFetch(Thread thread) {
        long deadline = System.nanoTime() + BOUND.toNanos();
        while (!parkedOnAFetch(thread)) {
            assertTrue(System.nanoTime() < deadline, "thread never waited for a token fetch");
            LockSupport.parkNanos(100_000);
        }
    }

    private static boolean parkedOnAFetch(Thread thread) {
        return thread.getState() == Thread.State.WAITING && Arrays.stream(thread.getStackTrace())
                .takeWhile(frame -> !frame.getClassName().equals(OAuth2TokenClient.class.getName()))
                .anyMatch(frame -> frame.getClassName().equals(CompletableFuture.class.getName())
                        && frame.getMethodName().equals("join"));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "latch not released");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void awaitBarrier(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A provider that only reads. */
    @FunctionalInterface
    private interface SecretReader extends CredentialProvider {
        @Override
        default void put(String credentialRef, String secretValue) {
            throw new UnsupportedOperationException();
        }

        @Override
        default void remove(String credentialRef) {
            throw new UnsupportedOperationException();
        }
    }
}
