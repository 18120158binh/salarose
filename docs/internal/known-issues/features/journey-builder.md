---
title: Journey builder known issues
contract: ../../features/journey-builder.md
updated: 2026-12-02
verified_at: 94bb994
---

# Journey builder known issues

| Id | Severity | Issue | Breaks |
|---|---|---|---|
| JBD-KI-27 | Wrong result | No segment entry or business event triggers, no segment conditions, and the condition split is still a segment node | JBD-FR-05, JBD-FR-15, JBD-FR-16, JBD-FR-17 |
| JBD-KI-35 | Missing | The v2 journey list offers no move for drafts kept in this browser | JBD-FR-28 |
| JBD-KI-36 | Departure | The Analytics tab's graph draws its own node cards, not the builder's | [Journey pages](../../features/journey-builder.md#journey-pages) |
| JBD-KI-37 | Risk | Journey analytics read only the hot transitions table, not the lakehouse | JBD-NFR-03, JBD-NFR-04 |
| JBD-KI-38 | Departure | The Journey tab refreshes its counts every 5 seconds, not every minute | JBD-FR-09, JBD-NFR-05 |

## JBD-KI-27. No segment entry or business event triggers, no segment conditions, and the condition split is still a segment node

- **Symptom.** The setup node's trigger list offers `price_drop` and `back_in_stock` as if a person did them, with no audience, so a campaign on them never starts for anyone. A setup node cannot start on a segment entry, and no node can test segment membership. The palette still calls the condition split a segment, and saves `node_type` `segment`.
- **Cause.** `NodeEditor.tsx` in `studio/app/campaign/components/` hardcodes the two business events, with their fields, next to the catalog events (from line 104). `studio/src/entities/journey/model/utils.ts` still names the node type `segment` (line 129). The contract changed on 2026-10-21 to trigger kinds, audiences, and `segment_membership` ([decision 0031](../../architecture/decisions/0031-reusable-segments-with-entry-triggers.md), [decision 0032](../../architecture/decisions/0032-fan-out-business-events-to-interested-people.md)). No segment exists to pick.
- **Evidence.** Read from the code.
- **Fix direction.** Build after [segments](../../features/segments.md) and the catalog's event kinds ([CAT-FR-16](../../features/event-catalog.md#functional-requirements)). Rename the node type in `studio`, `flattenCampaignTree`, `CampaignNode.load`, and `TransitionEngine` in one commit, as `AGENTS.md` requires for a node type.
- **Fixed by.** [JBD-FR-31](../../features/journey-builder.md#functional-requirements) with [JBD-FR-15 and JBD-FR-17](../../features/journey-builder.md#runtime-registry) (studio v3, not built yet). The v2 builder offers no business-event trigger while customer decision does not read business-event matches, and offers segment membership and segment entry once customer decision evaluates them. The segment-entry and segment-condition parts of this issue go when those registry entries ship in the v2 builder. The business-event trigger and the condition-split `node_type` rename stay open. The v2 builder says "Condition split" from the start, and the stored `segment` type changes only in the cross-stack commit above. The classic builder keeps this issue until it is removed.

Tracked in #223.

## JBD-KI-35. The v2 journey list offers no move for drafts kept in this browser

- **Symptom.** The list shows the classic builder's browser drafts as rows that open the classic builder, and no banner offers **Move drafts**.
- **Cause.** No server action moves browser drafts into `journey_drafts`. `JourneyList.tsx` in `studio/src/features/journey-analytics/ui/` reads them with `loadDrafts` and links each to `/campaign/<id>`.
- **Evidence.** Read from the code.
- **Fix direction.** Build the move of [Moving browser drafts to the server](../../features/journey-builder.md#moving-browser-drafts-to-the-server), show the banner, and drop the browser rows and their classic links.

## JBD-KI-36. The Analytics tab's graph draws its own node cards, not the builder's

- **Symptom.** On `/v2/journeys/[id]`, the Journey tab draws the builder's cards, laid out as the builder lays them out. The Analytics tab's graph draws other cards, with the node label only and no step kind or icon, in a different layout.
- **Cause.** `JourneyGraph.tsx` in `studio/src/features/journey-analytics/ui/` renders its own `StepCard` from the `campaign_nodes` rows. The builder's card face, `StepCardFace` in `studio/src/features/journey-builder/ui/StepCard.tsx`, takes a builder node parsed from `campaigns.root`.
- **Evidence.** Read from the code.
- **Fix direction.** Draw the analytics graph with `StepCardFace` and the builder layout, mapping each analytics row to its builder node by `node_id`, as the Journey tab does.

## JBD-KI-37. Journey analytics read only the hot transitions table, not the lakehouse

- **Symptom.** Every analytics view runs its node query against `user_campaign_state_transitions`, the table the state machine writes and the outbox reads. For a journey of 847,118 transitions it took 6.6 s on a cold cache (#66).
- **Cause.** `nodeAnalyticsQuery` in `studio/src/features/journey-analytics/model/queries.ts` reads `user_campaign_state_transitions` (from line 62). No transition history exists in a lakehouse to read instead.
- **Evidence.** Read from the code at `a29730c`. The time is from #66, measured on 2026-11-08.
- **Fix direction.** Once the lakehouse sink lands, read `transition_history` through Athena below the move boundary and combine it with the hot read, by [Read across both stores](../../architecture/components/lakehouse.md#read-across-both-stores). #66 tracks the latency on the current table.

Tracked in #105.

## JBD-KI-38. The Journey tab refreshes its counts every 5 seconds, not every minute

- **Symptom.** The Journey tab of a published journey asks for `campaign_node_stats` every 5 seconds. The owner set the interval to 1 minute on 2026-11-18 (JBD-FR-09), so the tab polls twelve times more often than the contract says, and twelve times more often than the view changes once it is a materialized view refreshed every minute (JEX-NFR-14).
- **Cause.** `REFRESH_MS` in `studio/src/features/journey-analytics/model/useNodeCompleted.ts` is `5000` (line 6), and `studio/src/features/journey-analytics/ui/__tests__/JourneyCanvasTab.test.tsx` advances the clock by 5000 ms per refresh.
- **Evidence.** Read from the code at `94bb994`. Not run.
- **Fix direction.** Set the interval to 60,000 ms and update the tests and the criterion of JBD-FR-09.

No issue tracks this.
