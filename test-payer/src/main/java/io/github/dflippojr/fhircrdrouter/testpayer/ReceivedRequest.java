package io.github.dflippojr.fhircrdrouter.testpayer;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * One request the pretend payer received, with the path and query exactly as they were on the wire.
 *
 * <p>A request can carry credentials in a header, in the body (a client secret, a signed assertion, the EHR's
 * {@code fhirAuthorization} token) or in the query. The accessors return them, so a test can check what was sent.
 * {@link #toString()} shows none of those values, only the method, the path, the header names and the body's
 * size, so a failed assertion or a log line that prints a request does not print a credential.
 */
public final class ReceivedRequest {

    private final String method;
    private final String path;
    private final String query;
    private final Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private final String body;

    ReceivedRequest(String method, String path, String query, Map<String, List<String>> headers, String body) {
        this.method = method;
        this.path = path;
        this.query = query;
        headers.forEach((name, values) -> this.headers.put(name, List.copyOf(values)));
        this.body = body;
    }

    public String method() {
        return method;
    }

    /** The path as sent, still percent-encoded. */
    public String path() {
        return path;
    }

    /** The query as sent, without the {@code ?}, or {@code null} when there was none. */
    public String query() {
        return query;
    }

    /** The names of the headers that were sent. Names are not case-sensitive. */
    public Set<String> headerNames() {
        return Set.copyOf(headers.keySet());
    }

    /** The first value of header {@code name}, or {@code null} when it was not sent. */
    public String header(String name) {
        List<String> values = headers.get(name);
        return values == null ? null : values.get(0);
    }

    /** The {@code Authorization} header, or {@code null} when it was not sent. */
    public String authorization() {
        return header("Authorization");
    }

    /** The body as UTF-8 text, empty when there was none. */
    public String body() {
        return body;
    }

    /** The method, path, header names and body size: no header value, query or body text. */
    @Override
    public String toString() {
        return method + " " + path + (query == null ? "" : "?(query left out)") + " headers=" + headers.keySet()
                + " body=" + body.length() + " chars";
    }
}
