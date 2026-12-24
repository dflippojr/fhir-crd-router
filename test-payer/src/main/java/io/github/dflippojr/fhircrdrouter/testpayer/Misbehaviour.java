package io.github.dflippojr.fhircrdrouter.testpayer;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * One way for the {@link PretendPayer} to go wrong. Give it to {@link PretendPayer#misbehave} for every request
 * from now on, or to {@link PretendPayer#misbehaveOnce} for the next one only.
 */
public final class Misbehaviour {

    /**
     * Answers one request. {@code normal} gives the reply the payer would have sent; asking for it uses up a turn
     * of {@link PretendPayer#answer}. {@code closed} opens when the payer closes.
     */
    @FunctionalInterface
    interface Answer {
        void send(HttpExchange exchange, Supplier<Reply> normal, CountDownLatch closed)
                throws IOException, InterruptedException;
    }

    private final String description;
    private final Answer answer;

    private Misbehaviour(String description, Answer answer) {
        this.description = description;
        this.answer = answer;
    }

    /** Sends the normal answer, but only after {@code delay}. Until then not even the headers arrive. */
    public static Misbehaviour slow(Duration delay) {
        requireNotNegative(delay);
        return new Misbehaviour("slow(" + delay + ")", (exchange, normal, closed) -> {
            Reply reply = normal.get();
            if (!closed.await(delay.toNanos(), TimeUnit.NANOSECONDS)) {
                reply.send(exchange);
            }
        });
    }

    /** Announces the normal answer's full length, sends the first half and drops the connection. */
    public static Misbehaviour cutOff() {
        return new Misbehaviour("cutOff()", (exchange, normal, closed) -> {
            Reply reply = normal.get();
            byte[] body = reply.bytes();
            reply.sendHeaders(exchange, body.length);
            exchange.getResponseBody().write(body, 0, body.length / 2);
            exchange.getResponseBody().flush();
            // The caller closes the exchange. With bytes still owed, the JDK server then drops the connection.
        });
    }

    /**
     * Sends the normal answer with spaces in front, so the body is {@code bytes} long and still JSON. No
     * {@code Content-Length} warns the caller.
     */
    public static Misbehaviour tooLarge(long bytes) {
        if (bytes < 1) {
            throw new IllegalArgumentException("bytes must be positive: " + bytes);
        }
        return new Misbehaviour("tooLarge(" + bytes + ")", (exchange, normal, closed) -> {
            Reply reply = normal.get();
            byte[] body = reply.bytes();
            byte[] spaces = new byte[64 * 1024];
            Arrays.fill(spaces, (byte) ' ');
            reply.sendHeaders(exchange, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                for (long left = bytes - body.length; left > 0; left -= spaces.length) {
                    out.write(spaces, 0, (int) Math.min(spaces.length, left));
                }
                out.write(body);
            }
        });
    }

    /** Answers 200 with an HTML page, as a proxy or a maintenance page in front of a payer does. */
    public static Misbehaviour notJson() {
        return reply("notJson()", new Reply(200, "<html><body>Down for maintenance</body></html>")
                .with("Content-Type", "text/html"));
    }

    /** Answers {@code code}, from 200 to 599, with a small JSON error body (none for 204 and 304). */
    public static Misbehaviour status(int code) {
        return reply("status(" + code + ")", error(code));
    }

    /**
     * Answers {@code code}, usually 429 or 503, with {@code Retry-After: <seconds>}
     * (<a href="https://www.rfc-editor.org/rfc/rfc9110#section-10.2.3">RFC 9110, section 10.2.3</a>).
     *
     * @param wait whole seconds, because that is all the header can say
     */
    public static Misbehaviour retryAfter(int code, Duration wait) {
        requireNotNegative(wait);
        if (wait.getNano() != 0) {
            throw new IllegalArgumentException("Retry-After is in whole seconds: " + wait);
        }
        return reply("retryAfter(" + code + ", " + wait + ")",
                error(code).with("Retry-After", Long.toString(wait.toSeconds())));
    }

    /**
     * Answers 401 whatever token was sent, a fresh one included
     * (<a href="https://www.rfc-editor.org/rfc/rfc6750#section-3.1">RFC 6750, section 3.1</a>). For a token that a
     * new one replaces, see {@link PretendPayer#expireTokens()}.
     */
    public static Misbehaviour refuseToken() {
        return reply("refuseToken()", Reply.unauthorized("The access token was refused"));
    }

    /** Answers 307 with {@code Location: location}, so a client that follows it sends the same request there. */
    public static Misbehaviour redirect(String location) {
        Objects.requireNonNull(location, "location");
        return reply("redirect", error(307).with("Location", location));
    }

    void send(HttpExchange exchange, Supplier<Reply> normal, CountDownLatch closed)
            throws IOException, InterruptedException {
        answer.send(exchange, normal, closed);
    }

    @Override
    public String toString() {
        return description;
    }

    private static Misbehaviour reply(String description, Reply reply) {
        return new Misbehaviour(description, (exchange, normal, closed) -> reply.send(exchange));
    }

    private static Reply error(int code) {
        if (code < 200 || code > 599) {
            throw new IllegalArgumentException("not a final HTTP status: " + code);
        }
        boolean noBody = code == 204 || code == 304;
        return new Reply(code, noBody ? "" : "{\"error\":\"pretend payer answers " + code + "\"}");
    }

    private static void requireNotNegative(Duration duration) {
        if (duration.isNegative()) {
            throw new IllegalArgumentException("must not be negative: " + duration);
        }
    }
}
