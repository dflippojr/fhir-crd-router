package io.github.dflippojr.fhircrdrouter.testpayer;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** A whole answer: JSON unless a header says otherwise. */
record Reply(int status, String body, Map<String, String> headers) {

    Reply(int status, String body) {
        this(status, body, Map.of("Content-Type", "application/json"));
    }

    /** 401 with the challenge RFC 6750 asks for. An expired and a revoked token share {@code invalid_token}. */
    static Reply unauthorized(String description) {
        return new Reply(401, "{\"error\":\"invalid_token\"}").with("WWW-Authenticate",
                "Bearer error=\"invalid_token\", error_description=\"" + description + "\"");
    }

    Reply with(String name, String value) {
        Map<String, String> next = new LinkedHashMap<>(headers);
        next.put(name, value);
        return new Reply(status, body, next);
    }

    byte[] bytes() {
        return body.getBytes(StandardCharsets.UTF_8);
    }

    /** Sends the status line and headers; {@code length} as {@link HttpExchange#sendResponseHeaders} takes it. */
    void sendHeaders(HttpExchange exchange, long length) throws IOException {
        headers.forEach(exchange.getResponseHeaders()::set);
        exchange.sendResponseHeaders(status, length);
    }

    void send(HttpExchange exchange) throws IOException {
        byte[] bytes = bytes();
        sendHeaders(exchange, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
    }
}
