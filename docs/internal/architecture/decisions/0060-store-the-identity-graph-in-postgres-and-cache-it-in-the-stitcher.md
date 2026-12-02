---
title: Store the identity graph in Postgres and cache it in the stitcher
id: "0060"
status: accepted
date: 2026-12-02
tags: [identity, storage, postgres, flink, state]
supersedes: ["0021"]
superseded_by: []
---

# 0060. Store the identity graph in Postgres and cache it in the stitcher

> Proposed. Every recommendation below is the lead's proposal, pending the owner. The owner decision on phone numbers in [Context](#context) was given to the lead, and accepting this record confirms it.

## Context

The [identity graph](../components/identity/identity-graph.md) contract was accepted on 2026-11-14, with the answers of [decision 0050](0050-one-account-per-person-no-unmerge-and-a-5-second-merge-bound.md). It leaves the storage to a record that amends [decision 0005](0005-keep-live-state-in-flink.md), and that record names the tables. This is that record.

Today the identity graph follows decision 0005. Each device keeps its identity set in the event parse job's keyed state for 7 days. The job upserts one `identity_graph` row per `domain_userid` on every event. A device that holds a `user_id` rereads the user's rows once a minute to pick up merges made on other devices ([decision 0021](0021-recheck-a-users-rows-to-carry-merges-to-the-users-devices.md)). An event with only a `user_id` reads the durable copy on every event ([decision 0012](0012-resolve-events-without-a-device-from-the-durable-copy.md)). Nothing records a merge, and no rule refuses one.

The contract asks for things this design cannot give:

- One record of each set that every device and job sees (IDG-FR-01, IDG-FR-03, IDG-FR-04).
- Merges applied to a set one at a time, also when two subtasks link the same set (IDG-FR-02).
- Limits per set and a refused merge that leaves both sets alone (IDG-FR-07, IDG-FR-13).
- A merge record per merge, and lookups by a retired `canon_id` (IDG-FR-05, IDG-FR-08).
- Nothing forgotten through inactivity (IDG-FR-10), and nothing lost on a restart without a checkpoint (IDG-NFR-03).
- A merge visible to every resolution within 5 seconds at the 99th percentile (IDG-NFR-02), with no Postgres query for a set that has not changed (IDG-NFR-01).

Five questions decide the storage. They follow, each with its options and one recommendation.

**Owner decision on phone numbers.** The owner decided on 2026-12-02 (given to the lead; confirmed when the owner accepts this record) that phone numbers are normalized by the [identifiers](../components/identity/identifiers.md#normalize-an-identifier) rules: the country code of the default country is prefixed, and the length is checked against the E.164 maximum of 15 digits. No phone library decides whether a number is valid. This overrides the phone rule of IAP-FR-08 in the [import applier](../components/import-applier.md), which reads validity from the phone library. Aligning the import applier is a separate change. The graph stores phone numbers in this one form, so every source that hands it a phone must give the same value (IDN-NFR-02).

## Decision

Proposed, pending the owner:

1. **Postgres holds the graph.** The tables below are the authority. The stitcher's keyed state caches a device's set, and it is no longer the source of truth.
2. **Three tables.** `identity_identifiers` maps each identifier to its set, `identity_sets` holds one row per root, live or retired, and `identity_merges` holds the merge records. They replace `identity_graph`.
3. **A merge is one Postgres transaction.** It locks the rows of both roots in `identity_sets` in `canon_id` order, checks the rules, and writes the merge. It runs on the stitcher's lookup threads.
4. **Merges reach other devices through `identity-merges`.** The event parse job reads the topic back and broadcasts it to every stitcher subtask. A device's next event then takes the winner. This replaces the once-a-minute recheck of decision 0021.
5. **The new tables start empty.** `identity_graph` is dropped, and its rows are not copied.

### 1. Where the graph lives

| Option | Against the contract |
|---|---|
| A. Postgres is the authority. Keyed state caches each device's set. | Meets IDG-FR-10 and IDG-NFR-03, since Postgres keeps every row with no TTL. Meets IDG-NFR-04 when the stitcher reads the primary, as it does now. A cache hit reads nothing (IDG-NFR-01). The cost is a Postgres transaction for each merge and each new identifier. |
| B. Flink keyed state is the authority, with Postgres as a projection, as decision 0005 has it now. | A set is keyed by device, so two devices of one person hold two copies, and no copy is the record (IDG-FR-01). The 7-day TTL forgets inactive devices (IDG-FR-10). A start without a checkpoint loses merges the projection has not written yet (IDG-NFR-03). |
| C. One Flink operator keyed by root holds the graph. | An event's root is the answer to the lookup, so the stream cannot be keyed by it before the lookup. A merge spans two roots, so no single key owns it. The TTL and restart problems of B remain. |

Recommendation: **A**. It amends decision 0005 for identity only: the durable copy becomes the record, and the stitcher writes it directly, in a transaction, instead of a separate writer projecting a stream. Metrics and journey progress keep decision 0005 and [decision 0052](0052-keep-hot-state-in-flink-and-a-redesigned-projection-in-postgres.md).

### 2. Tables and keys

Proposed shape. The migration that builds it carries the exact DDL.

| Table | Key | Columns | Serves |
|---|---|---|---|
| `identity_identifiers` | (`identifier_type`, `identifier_value`) | `canon_id`, the current root of the identifier's set; `created_at`; `updated_at`. Index on `canon_id`. | IDG-FR-01, IDG-FR-11, the limit check |
| `identity_sets` | `canon_id` | `retired_into`, null while the root is live; `created_at`; `retired_at` | IDG-FR-02 (the lock row), IDG-FR-05 (the chain), IDG-FR-12 |
| `identity_merges` | `retired_canon_id` | `merge_id`, `winning_canon_id`, `cause_event_id`, `cause_event_timestamp`, `linking_identifiers` as `jsonb`, `merged_at`. Index on `cause_event_id`. | IDG-FR-08, IDG-FR-09, the [identity merges](../components/identity/identity-merges.md#interfaces) message |

On a merge, the transaction rewrites `canon_id` on every identifier row of the retired set to the winner. The resolver's bound of 200 entries and the limits keep a set small, and merges are rare next to events. A lookup by identifier is then one index read, and the limit check is one count grouped by type over the joined `canon_id` values. A lookup by a retired `canon_id` follows `retired_into` to the live root (IDG-FR-05). A chain never loops, because a retired root never names a set again (IDG-FR-12).

| Option | Trade-off |
|---|---|
| A. Rewrite the retired set's identifier rows on a merge (proposed) | A merge writes up to one row per identifier of the smaller side. Every lookup and limit check reads one level. |
| B. Leave identifier rows on the old root, and follow the chain on every lookup | A merge writes two rows. But every lookup becomes a recursive walk, and a limit check must first gather every root that chains to the winner. |

`retired_canon_id` as the primary key of `identity_merges` holds IDG-FR-09 in the schema: a retired root can be retired once, so a replay cannot add a second record. `merge_id` is derived from the retired `canon_id`, as IMG-FR-02 requires.

Recommendation: **A**, with these names.

### 3. Serializing merges across subtasks

The stitcher is keyed by device ([decision 0012](0012-resolve-events-without-a-device-from-the-durable-copy.md)). Two devices of one person sit on two subtasks, and each can link the person's set with a different set at the same moment (the IDG-FR-02 acceptance case). [Decision 0002](0002-key-every-write-by-its-owner.md) says to key a write by its owner and add a lock only when keying cannot give one writer per row. A merge has two owners, the two roots, and neither is known until the lookup returns. Keying cannot serialize it.

| Option | Trade-off |
|---|---|
| A. A Postgres transaction locks both rows in `identity_sets` with `SELECT ... FOR UPDATE`, in `canon_id` order (proposed) | Two merges that touch one set wait for each other, and then apply in commit order (IDG-FR-02). Locking in one global order removes the cycle behind the deadlock that decision 0002 records, where two writers took the same locks in opposite orders. The transaction re-reads both roots after locking, so a root retired meanwhile is followed to its winner first. Runs on the lookup threads of [decision 0020](0020-read-the-identity-graph-off-the-streams-thread-inside-the-stitcher.md), so a merge waits like a read and does not block the stream. |
| B. Route every merge through one operator with parallelism 1 | Serial by construction, but every merge crosses the network to one subtask and back to the device's key, and that operator caps merge throughput. It still needs Postgres for durability, so it adds a hop without removing the transaction. |
| C. Advisory locks keyed by a hash of each root | Works if taken in a fixed order. Decision 0002's incident was advisory locks, and a row lock on `identity_sets` also guards the row it changes. |

Attaching a new identifier to an existing set takes the same lock. The transaction locks the set's `identity_sets` row, re-reads `retired_into` and follows it to the live root, checks the limit for the identifier's type, and inserts the identifier row under that root. Without the lock, an insert could race a merge and leave a row on a retired root, which breaks the one-level lookup and IDG-FR-05. It could also let two devices each add an email at once and push the set past its limit (IDG-FR-07, IDG-FR-13). Only an identifier that starts a set of its own skips the lock: it inserts its derived root into `identity_sets` and its own row, both with `ON CONFLICT DO NOTHING`, and reads the rows back. When two devices first see one email at the same moment, both read the same row, and the second event links through it as a merge.

Recommendation: **A**.

### 4. Reaching devices already in state within 5 seconds

A device whose set is cached does not query Postgres (IDG-NFR-01), so it needs to be told about a merge made elsewhere (IDG-FR-03, IDG-NFR-02).

| Option | Trade-off |
|---|---|
| A. The job reads `identity-merges` back and broadcasts it to every stitcher subtask (proposed) | Each subtask keeps a broadcast map from retired root to winner, held as long as device state, 7 days. A cached device whose root is in the map follows the map from winner to winner until it reaches a root the map does not retire, and takes that live root at its next event. On a start without a checkpoint the source reads from the latest offset: device state is empty then, so every device reads Postgres, which already holds every merge. Delay is the topic's end-to-end latency, well under 5 seconds when the job is healthy. Works for anonymous devices and email or phone links, which the recheck misses. Merges are rare, so the map stays small. A device whose state expired reads Postgres anyway. Needs a source on the job's own topic and a two-input stitcher. Flink 2.2 has no in-job iteration, as decision 0021 found, so the loop goes through Kafka. |
| B. Shorten the decision 0021 recheck to 5 seconds | No new wiring. One read per active logged-in device every 5 seconds, twelve times today's load, most of it finding nothing. Devices without a `user_id` are never rechecked, so a merge through email or phone does not reach them. |
| C. CDC on `identity_sets` | Fast, but adds a replication slot, which decision 0052 works to avoid, and the slot holds WAL while the job is down. |

The [identity merges](../components/identity/identity-merges.md) contract already requires the topic, keyed by the retired `canon_id`, so option A adds a reader of a topic the build creates anyway.

A merge record must not be lost between the Postgres commit and the Kafka write. If the job fails after the commit and replays the causing event, the transaction finds the roots equal and records nothing (IDG-FR-09). It then finds every `identity_merges` row whose `cause_event_id` is the event's, since one event can cause more than one merge, and publishes each record again with its own `merge_id`. Readers already apply a record twice safely (IMG-FR-02).

Recommendation: **A**. It supersedes decision 0021's recheck and its `IDENTITY_RECHECK_INTERVAL`.

### 5. Existing `identity_graph` rows

| Option | Trade-off |
|---|---|
| A. Start the new tables empty and drop `identity_graph` (proposed) | The owner confirmed on 2026-11-17 (#4) that the platform has never run in production and a new account starts empty. A derived root is the same function of type and value as before, so a `user_id` keeps `canon:<value>` (IDN-FR-12) without any copy. |
| B. Copy each row into `identity_identifiers` and `identity_sets` | Keeps rows that no account has. Each row holds a device and a user, so the copy must rebuild sets and has no merge history to rebuild them from. |

Recommendation: **A**.

## Why

Postgres as the record answers the requirements that keyed state cannot. Keyed state is per key and expires. A set spans keys and must never expire (IDG-FR-01, IDG-FR-10). Established platforms keep one central identity graph and resolve each event against it, as [decision 0012](0012-resolve-events-without-a-device-from-the-durable-copy.md) records for Segment Unify, mParticle IDSync, and Amplitude.

The write rate falls. Today the job upserts an `identity_graph` row on every event. Under this proposal it writes only for a new identifier or a merge, and a cache hit writes nothing. That is the direction decision 0052 takes for the busy tables.

The lock in option 3A is the narrow case decision 0002 allows. A merge has two owners that no key can name in advance, and a fixed lock order removes the deadlock that decision recorded.

The broadcast in option 4A turns a merge from something a device polls for into something it is told. Decision 0021 chose polling because a loop needed a new topic. The merges contract now requires that topic anyway.

## Alternatives considered

| Alternative | Why it lost |
|---|---|
| Keep decision 0005 for identity: Flink state as the record, Postgres as a projection | One copy per device, forgotten after 7 days, and lost on a restart without a checkpoint. Breaks IDG-FR-01, IDG-FR-10, and IDG-NFR-03. |
| A graph database or a key-value store beside Postgres | Decision 0052 rules out a new database. The graph is small per person, and its lookups are point reads that Postgres indexes cover. |
| Graph state in one keyed operator, keyed by root | A stream cannot be keyed by the result of the lookup it needs. A merge has two roots. |
| Shorten the recheck instead of broadcasting merges | Twelve times the read load, and anonymous devices and email or phone links still miss merges. |

## Consequences

If the owner accepts this record:

- Decision 0005's table changes for identity. The live copy is the stitcher's cache of each device's set. The durable copy, `identity_identifiers`, `identity_sets`, and `identity_merges`, is the record, written by the stitcher in a transaction. The other two rows of that table are unchanged.
- Decision 0021 is superseded. The recheck and `IDENTITY_RECHECK_INTERVAL` go.
- Decision 0012 still holds, against the new table. An event with only a `user_id` reads that identifier's row on every event and keeps no state.
- The stitcher's lookup threads also run merge transactions. A merge transaction locks `identity_sets` rows in `canon_id` order, and nothing else locks them.
- The event parse job writes and reads `identity-merges`. The stitcher becomes a keyed broadcast function.
- A replayed causing event republishes its merge record instead of writing a new one. Every sink on this path stays replay safe.
- The [identity stitching](../components/identity/identity-stitching.md) contract changes in the same change as the build, as the [overview](../components/identity/README.md#what-changes-when-the-drafts-are-accepted) says.
- The build is a schema migration. `infra/db/schema.sql`, the jOOQ names, the studio queries, and [the data model](../data-model.md) change with it.
- Linking imported emails and phones needs the import applier on the identifiers phone rule first, per the owner decision above.

## Related

- [Identity graph](../components/identity/identity-graph.md)
- [Identity stitching](../components/identity/identity-stitching.md)
- [Identity merges](../components/identity/identity-merges.md)
- [Identifiers](../components/identity/identifiers.md)
- [0002. Key every stateful write by its owner](0002-key-every-write-by-its-owner.md)
- [0005. Keep live state in Flink and a durable copy in Postgres](0005-keep-live-state-in-flink.md), amended for identity if accepted
- [0012. Resolve events without a device from the durable copy](0012-resolve-events-without-a-device-from-the-durable-copy.md)
- [0020. Read the identity graph off the stream's thread inside the stitcher](0020-read-the-identity-graph-off-the-streams-thread-inside-the-stitcher.md)
- [0021. Recheck a user's rows to carry merges to the user's devices](0021-recheck-a-users-rows-to-carry-merges-to-the-users-devices.md), superseded if accepted
- [0050. One account per person, no unmerge, and a 5 second merge bound](0050-one-account-per-person-no-unmerge-and-a-5-second-merge-bound.md)
- [0052. Keep hot state in Flink and a redesigned projection in Postgres](0052-keep-hot-state-in-flink-and-a-redesigned-projection-in-postgres.md)
