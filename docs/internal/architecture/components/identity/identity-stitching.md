---
title: Identity stitching
slug: identity-stitching
purpose: Give each person one id, canon_id, across their anonymous devices and their logged-in account.
status: accepted
implementation: shipped
area: event-processor
tags: [identity, graph, state, ingestion]
created: 2026-10-14
updated: 2026-12-02
version: 3.0
known_issues: ../../../known-issues/components/identity/identity-stitching.md
---

# Identity stitching

## Purpose

A shopper browses on a phone, logs in on a laptop, and buys. Journeys, metrics, and profiles must treat that as one person. Identity stitching resolves the identifiers on each event against the [identity graph](identity-graph.md), which links the identifiers a person uses into one set and names the set with one id, `canon_id`. Every later stage keys its state by `canon_id`.

## Scope

In scope:

- Resolving `domain_userid` and `user_id` on each event to a `canon_id` through the identity graph.
- Caching each device's `canon_id`, and moving the cache when the graph records a merge.
- Publishing the graph's merge records to `identity-merges`.
- Keeping one row per device in `identity_graph` until its readers move to the identity graph tables.

Out of scope:

- Parsing the identifiers from the hit. [Event ingestion](../event-ingestion.md) does that. The [identifiers](identifiers.md) contract defines identifier types and their normalized forms.
- The merge rules, the limits, and the merge records. The [identity graph](identity-graph.md) owns them.
- Moving journey state and metrics recorded under a retired `canon_id`. [Identity merges](identity-merges.md) owns that.
- `email` and `phone`. Stitching does not pass them to the graph yet.
- `network_userid`, the collector's cookie. It is not used for stitching.

## Terms

The [identity resolution overview](README.md#terms) defines identity set, `canon_id`, merge, winning `canon_id`, retired `canon_id`, and merge record.

| Term | Meaning |
|---|---|
| Identifier | A `domain_userid` or a `user_id` value, with its type. |
| `domain_userid` | A first-party cookie or mobile device id. Exists before login. |
| `user_id` | The logged-in account id. |
| Root | The one member of a set that names it. Its value is the set's `canon_id`. |
| Priority | A rank on a root: 3 for a `user_id` root, 2 for a `domain_userid` root. The higher rank wins a merge. |
| Cache | A device's last resolved `canon_id`, and the identifiers it resolved into that `canon_id`, in the stitcher's state. |

## Behavior

Before login, the events of a device get a `canon_id` derived from its `domain_userid`. When the shopper logs in, the graph merges the device's set into the user's set, and every later event from that device gets the user's `canon_id`. Earlier events keep the id they were published with. The merge is published to `identity-merges`, so later stages can move what they hold under the device's old `canon_id`.

An event with a `user_id` and no `domain_userid`, such as one sent from a server, has no device. It reads the graph on every event, as [Events without a device](#events-without-a-device) describes. The flowchart covers events with a `domain_userid`.

```mermaid
flowchart TD
	event[Event with domain_userid] --> follow[Follow the cached canon_id through the merges read back from identity-merges]
	follow --> known{Every identifier of the event in the cache?}
	known -->|Yes| cached[canon_id from the cache]
	known -->|No| graph[Resolve through the identity graph]
	graph -->|Succeeds| merges[Publish its merge records to identity-merges]
	merges --> keep[Cache the canon_id and the identifiers, unless a link was refused]
	keep --> write[Upsert the device's identity_graph row]
	keep --> out[canon_id on the event]
	graph -->|Fails| failed[canon_id from the cache, else the derived root; keep nothing]
	cached --> out
	failed --> out
```

## Algorithm

Events are partitioned by `domain_userid`, else by `user_id`. Each device keeps its cache in keyed state. An event without a `domain_userid` keeps no cache. An event with neither identifier is not partitioned by any value and skips stitching.

### Derive a root

Each identifier is keyed by its type and value, so a `user_id` and a `domain_userid` with one value are two identifiers ([identifiers](identifiers.md#derived-roots)). An identifier that starts a set of its own takes a derived root: the name-based UUID (version 3) of a UTF-8 string, `canon:` followed by the value for a `user_id`, and `canon-domain_userid:` followed by the value for a `domain_userid`. The same identifier always derives the same root, on any machine.

### Merge

The identity graph merges two sets by priority: the root with the higher priority wins, and on equal priority the root that sorts first as a string wins. A set holds at most one `user_id`, so an event that links two sets that each hold one is refused, and resolves to the set of its `user_id` ([identity graph](identity-graph.md#limits)).

### Resolve an event

1. Take the event's identifiers, highest priority first: its `user_id`, then its `domain_userid`.
2. For an event with a `domain_userid`, follow the cached `canon_id` through the merges read back from `identity-merges`, from each retired `canon_id` to its winner, until a `canon_id` that no merge retires. If it moved, the cache takes it.
3. If the cache holds every identifier of the event, the event gets the cached `canon_id`. Nothing is read.
4. Otherwise resolve the identifiers through the identity graph with the event's `event_id` and event time. The graph returns the `canon_id`, the merges it recorded, the merges that an earlier run of the same event recorded, and the links it refused.
5. Publish every merge record it returned to `identity-merges`, keyed by the retired `canon_id`.
6. Count every refused link by reason and type, and log both `canon_id` values: the first refusal of each reason and type, then at most one line a minute per subtask.
7. Follow the returned `canon_id` through the merges read back, as in step 2.
8. For a device, cache the result. When no link was refused, the event's identifiers join the cache if the `canon_id` is the cached one, else they replace it. A refused link leaves an identifier of the event in another set, so the cache does not take the event, and the device's next event with that identifier reads the graph again.

A resolution does not hold the events of other devices or users. An event that needs one waits for it, and the later events of its device, or of its user for events without a device, wait behind it, so each device's events keep their order. At most 100 resolutions per stitcher subtask run at once. Past that, the stream waits for one of them to finish. A restart resolves again for the first waiting event. A second run of a causing event records no merge and publishes the recorded one again (IDG-FR-09).

A resolution that fails, or that runs past the lookup timeout, is not taken for "no set". The event gets the cached `canon_id` if the cache holds its highest-priority identifier, else that identifier's derived root. Nothing is cached, no merge is recorded, and no `identity_graph` row is written, so the next event resolves again.

### Merges reach every device and later stages

The stitcher reads `identity-merges` back and gives every subtask every merge record, so each subtask knows which `canon_id` retired into which. A device whose cached `canon_id` was retired takes the winner at its next event, without a query. A subtask keeps each merge 7 days after its `merged_at`, as long as a device keeps its cache. A device whose cache expired reads the graph, which holds every merge.

When the job starts without a checkpoint, it reads `identity-merges` from its committed offset, else from the latest. Its caches are empty then, so every device reads the graph, which holds every merge.

Later stages read `identity-merges` and move what they hold under the retired `canon_id`, as [identity merges](identity-merges.md) describes. Events already published keep their `canon_id`.

### Write the durable copy

Each event with a `domain_userid` that resolves through the graph, or whose cached `canon_id` moves to a winner, upserts that device's row in `identity_graph` with the event's `canon_id`. An event without a `user_id` keeps the stored `user_id`. Every write sets `updated_at` to the time of the write. Writes are batched. A batch is written when it is full or 200 ms after its first row, whichever comes first. Operators can change both bounds. A batch that fails is written again one row at a time. A row that the database rejects for its data, with an SQLState of class 22 or 23, is skipped and never written. Any other failure is retried up to 3 times. After the third retry fails, the job fails and replays from its last checkpoint. The events for one device in one batch become one upsert with the same result as upserting them in arrival order: the last event's `canon_id`, and the last non-null `user_id`. Nothing reads `identity_graph` to resolve events.

### Events without a device

An event with a `user_id` and no `domain_userid` resolves its `user_id` through the graph on every event, and keeps no cache ([decision 0012](../../decisions/0012-resolve-events-without-a-device-from-the-durable-copy.md)). It gets the `canon_id` of the user's set, or the derived root of the `user_id` when the graph does not hold it yet. It writes no `identity_graph` row. A resolution that fails gives the derived root of the `user_id`.

An event with neither identifier skips stitching. It reads nothing, keeps nothing, and keeps a null `canon_id`. No placeholder value stands in for the missing identifiers, so these events do not all land in one partition.

### Worked example

Write `U(x)` for the derived root of `x`.

1. An anonymous phone sends `domain_userid = cookie_phone`. The graph starts the set `{cookie_phone}` with root `U(cookie_phone)`. The event's `canon_id` is `U(cookie_phone)`, and the phone caches it.
2. The shopper logs in as `usr_1001` on the phone. The cache does not hold `usr_1001`, so the event resolves through the graph. The graph starts `{usr_1001}`, then merges the phone's set into it, since a `user_id` root wins. It records `U(cookie_phone)` retired into `U(usr_1001)`, and the stitcher publishes the record to `identity-merges`. The event's `canon_id` is `U(usr_1001)`.
3. The shopper logs in as `usr_1001` on a laptop with `domain_userid = cookie_laptop`. The graph finds `usr_1001` and adds `cookie_laptop` to its set. The event's `canon_id` is `U(usr_1001)`.
4. The phone sends another anonymous event. The cache holds `cookie_phone` under `U(usr_1001)`, so nothing is read.

## Functional requirements

| Id | Requirement |
|---|---|
| IDS-FR-01 | An identifier that the graph does not hold must resolve to its derived root, as defined in [Derive a root](#derive-a-root). |
| IDS-FR-02 | An event with both a `user_id` and a `domain_userid` must link their sets through the graph. A `user_id` root must win over a `domain_userid` root. |
| IDS-FR-03 | Ties between roots of equal priority must go to the root that sorts first as a string. |
| IDS-FR-04 | Resolution must return the `canon_id` of the `user_id`'s set when the event has one, else of the `domain_userid`'s set, else null. |
| IDS-FR-05 | An event whose identifiers are not all in the device's cache must resolve through the identity graph. |
| IDS-FR-06 | Each event with a `domain_userid` that resolves through the graph, or whose cached `canon_id` moves, must upsert one `identity_graph` row for that `domain_userid` with its `canon_id`. An event whose resolution failed writes no row. |
| IDS-FR-07 | The upsert must not replace a stored `user_id` with null. |
| IDS-FR-08 | The upsert must set `updated_at` to the time of the write. |
| IDS-FR-09 | A failed resolution must not stop the stream. The event gets the cached `canon_id` when the cache holds its highest-priority identifier, else that identifier's derived root. Nothing is cached, no merge is recorded, and no row is written. |
| IDS-FR-10 | Every merge record the graph returns, recorded now or by an earlier run of the same event, must be published to `identity-merges`, keyed by the retired `canon_id`. |
| IDS-FR-11 | A device whose cached `canon_id` a merge read back from `identity-merges` retired must take the winner, following any chain, at its next event. |
| IDS-FR-12 | Every refused link must be counted by reason and type, and logged with both `canon_id` values, at most one line a minute per reason and type after the first. |

## Non-functional requirements

| Id | Requirement |
|---|---|
| IDS-NFR-01 | Resolving an event whose identifiers are all in the device's cache must not query Postgres. An event without a `domain_userid` keeps no cache, so it queries Postgres on every event. |
| IDS-NFR-02 | A device's cache holds its `domain_userid` and at most one `user_id`. |
| IDS-NFR-03 | A device's cache expires 7 days after the device's last event. It reads as empty from then on, and its storage is removed within the following hour. A subtask keeps each merge read back 7 days after its `merged_at`. |
| IDS-NFR-04 | Resolutions must read the primary database, not a replica. |
| IDS-NFR-05 | A resolution waits a bounded time for a connection and for each statement. A resolution past that time counts as failed. |
| IDS-NFR-06 | A resolution holds only the events of the key that needs it: the event's device, else its user. |

## Interfaces

| Direction | Interface | Contract |
|---|---|---|
| In | Parsed event fields | `domain_userid`, `user_id`, `event_id`, and the event time, normalized by [event ingestion](../event-ingestion.md) |
| Out | `canon_id` on the parsed event | UUID string, or null |
| Read and write | Identity graph tables `identity_identifiers`, `identity_sets`, `identity_merges` | Through the [identity graph](identity-graph.md). See [the data model](../../data-model.md). |
| Out | Kafka `identity-merges` | One message per merge record, keyed by the retired `canon_id`, at least once. [Identity merges](identity-merges.md#interfaces) defines the message. |
| In | Kafka `identity-merges` | Read back by every stitcher subtask. A message that does not parse is logged and skipped. |
| Write | `identity_graph` | One row per `domain_userid`: `user_id`, `canon_id`, `created_at`, `updated_at`. |

## Failure handling

| Case | Behavior |
|---|---|
| The graph's store is unreachable, or a resolution times out | Log a warning. Publish the event with the cached `canon_id` when the cache holds its highest-priority identifier, else that identifier's derived root. Cache nothing, record no merge, and write no row, so the next event resolves again. The stream keeps running. |
| The graph refuses a link | Count it and log both `canon_id` values. The event gets the `canon_id` the graph returns. The cache does not take the event. |
| A causing event runs again after a restart | The graph records nothing new and returns the recorded merges. They are published again with the same `merge_id`. |
| `identity_graph` rejects a row for its data | Skip that row, log it, and count it. The stream keeps running. |
| A message on `identity-merges` does not parse | Log it and skip it. |
| Restart | Caches and the merges read back are restored from the checkpoint. Without one, caches start empty and every device reads the graph. |

## Acceptance criteria

- Given an empty graph, when `domain_userid = d1` arrives, then `canon_id` is `U(d1)`. (IDS-FR-01)
- Given `d1` resolved to `U(d1)`, when `d1` arrives with `user_id = u1`, then `canon_id` is `U(u1)`, `identity-merges` gets a record keyed by `U(d1)` with winner `U(u1)`, and a later anonymous event from `d1` also gets `U(u1)`. (IDS-FR-02, IDS-FR-04, IDS-FR-10)
- Given `(d1, u1)` resolved on `d1`, when `(d1, u1)` and then `(d1, null)` arrive, then neither queries Postgres. (IDS-NFR-01)
- Given `d1` cached on `U(d1)`, when a merge of `U(d1)` into `U(u1)` arrives on `identity-merges`, then `d1`'s next event gets `U(u1)` without a query, and `d1`'s row gets `U(u1)`. (IDS-FR-11)
- Given `d1` cached on `A`, when merges `A` into `B` and `B` into `C` arrive, then `d1`'s next event gets `C`. (IDS-FR-11)
- Given `d1` cached on `U(d1)` and a merge of `U(d1)` into `U(u1)` in the graph, when the job restarts without a checkpoint, then `d1`'s next event gets `U(u1)`. (IDS-FR-05)
- Given a device that sent its last event 30 days ago and whose set merged meanwhile, when it sends an event, then it gets its set's current `canon_id`. (IDS-NFR-03)
- Given an event `(null, u1)`, then it reads the graph each time, keeps no cache, and writes no row. (IDS-NFR-01)
- Given a causing event whose merge was recorded, when the event runs again on an empty cache, then the same merge record is published again. (IDS-FR-10)
- Given `(d1, u1)` resolved, when `(d1, u2)` arrives, then the link is refused and counted with reason `limit` and type `user_id`, the event gets `U(u2)`, `d1`'s next anonymous event gets `U(u1)`, and its next `(d1, u2)` reads the graph again. (IDS-FR-12)
- Given `d1` cached on `U(d1)`, when `(d1, u2)` arrives and the resolution fails, then the event gets `U(u2)`, nothing is published to `identity-merges`, no row is written, and a later anonymous event from `d1` still gets `U(d1)`. (IDS-FR-09)
- Given a stored row with `user_id = u1` for `d1`, when an anonymous event from `d1` is written, then the row's `user_id` is still `u1`. (IDS-FR-07)
- Given an event with neither `domain_userid` nor `user_id`, then its `canon_id` is null, it reads nothing, keeps nothing, and writes no row. (IDS-FR-04)
- Given a slow resolution for `d1`, then events of `d2` are published meanwhile, and `d1`'s events are published in order once it completes. (IDS-NFR-06)

## Related

- [Identity resolution overview](README.md)
- [Identifiers](identifiers.md)
- [Identity graph](identity-graph.md)
- [Identity merges](identity-merges.md)
- [Event ingestion](../event-ingestion.md)
- [0012. Resolve events without a device from the durable copy](../../decisions/0012-resolve-events-without-a-device-from-the-durable-copy.md)
- [0020. Read the identity graph off the stream's thread inside the stitcher](../../decisions/0020-read-the-identity-graph-off-the-streams-thread-inside-the-stitcher.md)
- [0060. Store the identity graph in Postgres and cache it in the stitcher](../../decisions/0060-store-the-identity-graph-in-postgres-and-cache-it-in-the-stitcher.md)
- [Known issues](../../../known-issues/components/identity/identity-stitching.md)
