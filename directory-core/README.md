# directory-core

Core contracts and the default implementations:

- `ConnectionRecord` — immutable record for one payer+environment's endpoint
  and auth metadata. Built via `ConnectionRecord.builder()...build()`.
  `authType` sets app-layer auth (`NONE`, `API_KEY`,
  `OAUTH2_CLIENT_CREDENTIALS`, `OAUTH2_PRIVATE_KEY_JWT`, `CDS_HOOKS_JWT`).
  The optional `mtlsCredentialRef` adds mutual TLS on top of any of them. See
  the `client-sdk` README for which fields each auth type needs.
- `ConnectionStore` — pluggable persistence; `FileBasedConnectionStore` is
  the v1 default (flat YAML file, read and written whole). A write changes only
  the text of its own entry; see "What a write changes" below. Writes are atomic
  (temp file + move), so a crash never leaves a partial file, but there is no
  cross-process locking: one process must own the file.
  One entry this version cannot read (a missing required field, or a property
  or enum constant from a newer version) does not break the others: other
  payers resolve, a lookup of that entry's payer or key throws
  `InvalidConnectionRecordException`, `invalidEntries()` lists it, and writes
  keep it, and any unknown field, as read. See "Unreadable entries" below.
- `CredentialProvider` — pluggable secret resolution; the default
  implementation lives in the sibling `credential-store-encrypted-local`
  module to keep crypto code out of the core module.
- `PayerRouter` — the actual "router": `resolve(payerId[, environment])`,
  v1 routes by explicit payer ID only.

## Example

```java
ConnectionStore store = new FileBasedConnectionStore(Path.of("connections.yaml"));
store.save(ConnectionRecord.builder()
        .payerId("PAYER-1")
        .environment(Environment.PRODUCTION)
        .baseUrl("https://payer.example.com/cds")
        .authType(AuthType.API_KEY)
        .credentialRef("payer-1-prod-key")
        .igVersion("crd-2.0.1")
        .build());

PayerRouter router = new PayerRouter(store);
ConnectionRecord record = router.resolve("PAYER-1");
```

## Recording a verified connection

`lastVerifiedAt` records when a connection last passed a check. Nothing sets it
automatically. `record.withLastVerifiedAt(instant)` returns a copy with only that
field changed (`updatedAt` keeps its value); save the copy to record it. The
`client-sdk` README's "Verifying a connection" section shows the check that
produces the instant:

```java
ConnectionVerification report = client.verify(record);
if (report.ok()) {
    store.save(record.withLastVerifiedAt(report.checkedAt()));
}
```

Through `AuditedConnectionStore`, that save is recorded as `connection.update`
with `lastVerifiedAt` as the only changed field.

## What a write changes

`save` and `delete` change only the text of the entry they are about. Every
other entry, comment and blank line stays byte for byte, whatever it holds:
tags, anchors, a newer version's fields, quoting, CRLF line ends.

- `save` of a new key adds an entry at the end of the list. The text before it
  is unchanged.
- `save` over a stored key writes that entry anew, in place. Fields this version
  does not know survive; the entry's own comments, quoting and layout do not.
- `delete` removes the lines from the entry's dash to its last value. A comment
  above the entry belongs to no entry, so it stays, and then stands above the
  next one. A list left with no entry is written as `[]`.
- A list in flow style (`[{...}]`) is written anew as a list in block style.
  Comments inside the brackets are lost; those around it stay.

A write refuses with a `RouterException`, and leaves the file as it was, when:

- an entry it writes anew holds something the YAML writer cannot keep: an
  anchor, an alias, any explicit tag (`!!str 3`, a newer version's type id
  `!<limit>`), a duplicate key, or a number with a leading zero in a field
  this version does not know. A field the save sets is written over, so it does
  not count. In a flow list this holds for every entry that stays, not only the
  saved one;
- it would remove or replace an entry whose anchor another entry uses;
- the list itself has a tag or an anchor, or the file holds a second YAML
  document (even after an empty or `null` first one);
- the new text, parsed before it replaces the file, would not read back as it
  should. This happens when a block scalar would take in the text next to it:
  adding an entry after a block scalar (`|` or `>`) with no line end at the end
  of the file, or deleting the entry between a `|+` scalar and a blank line. It
  also happens when the file would grow over the YAML parser's 3 MB limit;
- the record, or a field the save keeps from the stored entry, holds text the
  YAML writer cannot keep: the first half of a surrogate pair with another
  character after it.

Where one stored entry is the cause, the message names that entry and, where
there is one, the field. Where the record is the cause, it names the record's
field and says to change the record. It says to edit the file by hand only where
the stored file is the cause. It never shows a value.

## Unreadable entries

`FileBasedConnectionStore` binds each list entry on its own. An entry it cannot
bind stays in the file and out of `findAll()`:

```java
for (FileBasedConnectionStore.InvalidEntry bad : store.invalidEntries()) {
    // index, payerId and environment (null where unreadable), and problem:
    // the exception class, e.g. UnrecognizedPropertyException
}
```

`resolve` of that entry's key, and `findByPayerId` of its payer, throw
`InvalidConnectionRecordException` (a `RouterException`) with the payer,
environment and problem class, never a field value. To repair it, `save` a
complete record with the same key, which lays its fields over the stored entry
in place, or `delete` the key. A field this version does not know is kept by a
save, so an entry a newer version wrote stays unreadable here after an older
writer's update. An entry whose environment this version does not know matches
no key, so only a hand edit removes it. An unreadable entry never blocks a
write to another entry of a list in block style.

## Audit foundation

Optional actor-attributed JSONL history and the owner read/export API are documented
in [AUDIT.md](AUDIT.md). It is opt-in: `AuditedConnectionStore` and
`AuditedCredentialProvider` wrap the stores you already use, and the plain
constructors stay audit-disabled.
