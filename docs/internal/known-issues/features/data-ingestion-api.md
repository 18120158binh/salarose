---
title: Data ingestion API known issues
contract: ../../features/data-ingestion-api.md
updated: 2026-12-02
verified_at: 94bb994
---

# Data ingestion API known issues

`POST /v1/events`, `POST /v1/business-events`, and source keys are built in `studio`. The two routes move to a service of their own ([decision 0057](../../architecture/decisions/0057-run-the-data-ingestion-api-as-its-own-service.md)). Paths are relative to `studio/` unless they start with `shared/` or `infra/`.

| Id | Severity | Issue | Breaks |
|---|---|---|---|
| DIA-KI-02 | Risk | The app does not refuse plain HTTP | DIA-NFR-06 |
| DIA-KI-04 | Risk | Event writes queue behind one Kafka transaction per process | DIA-NFR-02 |
| DIA-KI-05 | Risk | An app id can hold only one key | DIA-FR-18 |
| DIA-KI-06 | Risk | The API runs inside studio | DIA-FR-41 |
| DIA-KI-07 | Risk | A resent event counts twice once the person's dedupe window has moved past it | DIA-FR-08 |
| [CAT-KI-04](event-catalog.md#cat-ki-04-catalog-rows-and-senders-use-bare-event-names-with-no-vendor-prefix) | Blocking | Senders and catalog rows use bare event names. Tracked in the event catalog's page. | DIA-FR-10 |

## DIA-KI-02. The app does not refuse plain HTTP

- **Symptom.** A request that reaches the app over HTTP is served, and its source key crosses the network in clear text.
- **Cause.** `authenticateSourceKey` in `shared/ingestion/sourceKeyAuth.ts`, which both routes and the data import routes use, does not check the scheme. It relies on the ingress to terminate TLS and redirect HTTP.
- **Evidence.** Read from the code. Whether each deployment's ingress redirects HTTP is not checked.

## DIA-KI-04. Event writes queue behind one Kafka transaction per process

- **Symptom.** Each `studio` replica commits one request's batch at a time, so all source keys together get at most one Kafka commit round trip per request per replica. Several keys each posting at the default 100 requests per second can wait or time out before any reaches its rate limit.
- **Cause.** `publish` in `shared/ingestion/businessEventProducer.ts` chains every request of both routes on one queue, because a transactional producer runs one transaction at a time. `POST /v1/events` shares it, so person and business events wait for each other.
- **Evidence.** Read from the code. Throughput is not measured.

## DIA-KI-05. An app id can hold only one key

- **Symptom.** Creating a second key for an app id fails while the first is not revoked, so rotating a key leaves the sender with `401` until it has the new key.
- **Cause.** The partial unique index `ingestion_source_keys_active_app_id_key` on `ingestion_source_keys (app_id) WHERE revoked_at IS NULL` in `infra/db/schema.sql` allows one key that is not revoked. The create in `shared/lib/db.ts` turns the index's unique violation into a refusal. [Decision 0048](../../architecture/decisions/0048-ingestion-keeps-tracker-parity-a-per-replica-limit-and-two-keys-for-rotation.md) allows two.
- **Evidence.** Read from the schema and the code. The fix drops the index in a migration, and the create action counts the app id's keys that are not revoked and inserts in one transaction that holds `pg_advisory_xact_lock` on the app id. The lock serializes concurrent creates for one app id, so two of them cannot both see one key and leave three.

## DIA-KI-06. The API runs inside studio

- **Symptom.** A `studio` deploy, restart, or outage refuses or delays events on `POST /v1/events` and `POST /v1/business-events`. The API scales with `studio`'s replicas.
- **Cause.** The routes are Next route handlers in `app/v1/events/route.ts` and `app/v1/business-events/route.ts`, built into the `studio` image.
- **Evidence.** Read from the code at `fe53fe6`.
- **Fix direction.** Build the service of [decision 0057](../../architecture/decisions/0057-run-the-data-ingestion-api-as-its-own-service.md) with the same routes and checks, give it read access to `ingestion_source_keys` and write access to the two topics, then remove the two route handlers from `studio`. DIA-KI-02 and DIA-KI-04 move with the code.

## DIA-KI-07. A resent event counts twice once the person's dedupe window has moved past it

- **Symptom.** A client resends a batch after a timeout or a `5xx`, as DIA-NFR-04 allows, and an event in it counts twice in the person's metrics and journeys. This happens when, before the resend arrives, the person has 512 newer accepted events, or has had no accepted event for `USER_METRICS_STATE_RETENTION_DAYS` (31 days by default), or has been merged into another `canon_id`.
- **Cause.** DIA-FR-08 has no limit, but the customer decision job, which the API relies on for it, dedupes only within DEC-FR-01's window. `CustomerBehaviorProcessFunction` in `event-processor/.../jobs/customerdecision/transforms/` keeps a person's accepted event ids in a ring of `REMEMBERED_EVENT_IDS = 512` slots, and `rememberEvent` forgets the oldest id when it takes its slot. The ring has the state TTL of `stateRetentionDays`, so all of it expires after a quiet period. The state is keyed by `canon_id` (`CustomerDecisionJob`, `keyBy(CustomerBehaviorProcessFunction::canonIdOf)`), and nothing copies the ring to the surviving `canon_id` on a merge, so the survivor has never seen the id.
- **Evidence.** Read from the code. No test resends past the window.
- **Fix direction.** Either bound DIA-FR-08 to DEC-FR-01's window in the contract, or dedupe on `event_id` in the API or a store with a stated retention. Which one is an open decision.
