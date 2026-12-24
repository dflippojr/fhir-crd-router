# test-payer

A pretend payer for your tests: a small CDS Hooks server that runs inside the
test, answers with synthetic cards, and goes wrong when you tell it to. It
needs nothing but the JDK, and it does not imitate any real payer.

```xml
<dependency>
  <groupId>io.github.dflippojr</groupId>
  <artifactId>test-payer</artifactId>
  <version>0.1.0-SNAPSHOT</version>
  <scope>test</scope>
</dependency>
```

```java
try (PretendPayer payer = PretendPayer.start()) {
    ConnectionRecord record = ConnectionRecord.builder().payerId("P").environment(Environment.SANDBOX)
            .baseUrl(payer.baseUrl()).authType(AuthType.NONE).build();

    payer.misbehaveOnce(Misbehaviour.status(503));
    // ... run your code against the record: the first call fails, the second one works ...

    assertEquals(2, payer.hookRequests().size());
}
```

It listens on `127.0.0.1` only, on a free port, so tests can run side by side.
It offers one service for each of the six CRD hooks, with the hook's name as
the service id (`order-sign`, `order-select` and so on). For OAuth2, give the
record `payer.tokenUrl()` as its `tokenEndpoint`. The payer checks no
credential: every secret works until you ask for a refusal.

## Choose the answers

- `changeServices(new Service(id, hook, description))` offers exactly these
  services from now on.
- `answer(serviceId, json)` sends this body for that service. Give several
  bodies and each call gets the next one; the last one repeats. The body is sent
  as it is, so it can also be a broken one.

## Make it go wrong

`misbehave(...)` applies to every request from now on, `misbehaveOnce(...)` to
the next one only, and `behave()` ends it all. Token requests always work.

The last column is what `CdsHooksClient` does with it. Each row is a test in
[`PretendPayerMisbehaviourTest`](../client-sdk/src/test/java/io/github/dflippojr/fhircrdrouter/client/PretendPayerMisbehaviourTest.java).

| The payer is or does | Call | What the client does |
|---|---|---|
| Slow | `misbehave(Misbehaviour.slow(duration))` | Gives up at its request timeout (10 seconds unless set) with a `PayerCallException` whose `timedOut()` is true. It does not try again. A slow answer inside the timeout is a normal answer. |
| Cut off halfway | `misbehave(Misbehaviour.cutOff())` | Fails with a `PayerCallException` that has no status and is not a timeout. It does not try again and never returns half an answer. |
| Too large | `misbehave(Misbehaviour.tooLarge(bytes))` | Stops reading at 16 MiB (`CdsHooksClient.MAX_RESPONSE_BYTES`) and fails with a `PayerCallException`. An answer of exactly that size is accepted. |
| Not JSON | `misbehave(Misbehaviour.notJson())` | Fails with a `RouterException` that says the body is unparseable. It is not a `PayerCallException`, because the exchange itself worked. |
| Wrong status | `misbehave(Misbehaviour.status(500))` | Fails with a `PayerCallException` that carries the status and the start of the body. It does not try again. |
| `Retry-After` | `misbehave(Misbehaviour.retryAfter(429, duration))` | Fails, and the exception's `retryAfter()` gives the wait. With a `RetryPolicy` it waits that long and tries again, unless the wait is longer than the policy allows: then it fails at once. |
| An expired token | `expireTokens()` | With OAuth2 it fetches a new token, sends the call again, and the call works. With an API key there is nothing to fetch, so the call fails with status 401. |
| A refused token | `misbehave(Misbehaviour.refuseToken())` | With OAuth2 it tries once more with a new token, and then fails with status 401. |
| A redirect | `misbehave(Misbehaviour.redirect(url))` | Does not follow it. The call fails with status 307 and nothing is sent to the other address. |
| A changed service list | `changeServices(...)` | Sees the new list at the next discovery, because it keeps no copy. A call to a service that is gone fails with status 404. |
| Different on the second try | `misbehaveOnce(...)`, or `answer(serviceId, first, second)` | Treats each call on its own: the first one fails or gets the first answer, the next one gets the other. |

## See what was sent

`received()` lists every request in order. `discoveryRequests()`,
`hookRequests()` and `tokenRequests()` list one kind each. A request has
`method()`, `path()`, `query()`, `header(name)`, `authorization()` and
`body()`.

Those methods return what was sent, credentials included, so that a test can
check them. Printing a request or the payer does not: `toString()` shows the
method, the path, the header names and the size of the body, and no header
value, query or body text. The payer writes no log.
