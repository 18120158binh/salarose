import type { SqlQuery } from '@/lib/db'
import { metricLabel, metricValue, parseBuckets, parseMetricFunction, type MetricLabel, type MetricValue } from './metrics'
import type { SearchText } from './search'

type Row = Record<string, unknown>

/** CUS-FR-05, CUS-FR-06: each profile table shows this many rows and counts the rest. */
export const PAGE_SIZE = 50

/** A slice of a longer list: the rows shown and how many more exist. */
export type Shown<T> = { readonly rows: readonly T[]; readonly more: number }

export type PersonSummary = {
  readonly canonId: string
  /** The user id the person's identity set holds, if any. A set holds at most one. */
  readonly newestUserId: string | null
  readonly devices: number
  readonly firstSeen: number | null
  readonly lastSeen: number | null
}

export type Identity = {
  readonly deviceId: string
  readonly userId: string | null
  readonly firstSeen: number | null
  readonly lastSeen: number | null
}

export type MetricRow = {
  readonly metricId: string
  readonly label: MetricLabel
  readonly asOf: number
  /** A PAUSED definition is not updated, so its stored value shows marked "Not updating". */
  readonly paused: boolean
  readonly value: MetricValue
}

const epochMs = (column: string) => `(extract(epoch FROM ${column}) * 1000)::bigint`

// Every read of identity_identifiers here walks its primary key (identifier_type, identifier_value) or
// idx_identity_identifiers_canon (canon_id, identifier_type). Its updated_at moves only when a merge
// moves the identifier, so last seen is the person's latest new identifier or merge, not their latest event.
function summarySql(canon: string): string {
  return `SELECT
  (SELECT count(*)::int FROM identity_identifiers i WHERE i.canon_id = ${canon} AND i.identifier_type = 'domain_userid') AS devices,
  (SELECT ${epochMs('min(i.created_at)')} FROM identity_identifiers i WHERE i.canon_id = ${canon}) AS first_seen,
  (SELECT ${epochMs('max(i.updated_at)')} FROM identity_identifiers i WHERE i.canon_id = ${canon}) AS last_seen,
  (SELECT i.identifier_value FROM identity_identifiers i WHERE i.canon_id = ${canon} AND i.identifier_type = 'user_id'
   ORDER BY i.updated_at DESC, i.identifier_value LIMIT 1) AS newest_user_id`
}

/**
 * CUS-FR-01, CUS-FR-11. A retired person id finds the person its merges lead to (IDG-FR-05). Each match reads one index: the primary key of identity_identifiers for the
 * device id and for the user id and its contact forms, idx_identity_identifiers_canon for a person id,
 * and the primary keys of user_campaign_state_transitions and user_metrics, which start with canon_id.
 */
export function searchQuery(search: SearchText): SqlQuery {
  return {
    text: `WITH RECURSIVE chain AS (
  SELECT canon_id, retired_into FROM identity_sets WHERE canon_id = $1 AND retired_into IS NOT NULL
  UNION ALL SELECT s.canon_id, s.retired_into FROM identity_sets s JOIN chain c ON s.canon_id = c.retired_into
), hits AS (
  SELECT canon_id FROM identity_identifiers WHERE identifier_type = 'domain_userid' AND identifier_value = $1
  UNION SELECT canon_id FROM identity_identifiers WHERE identifier_type = 'user_id' AND identifier_value = ANY($2::text[])
  UNION (SELECT canon_id FROM identity_identifiers WHERE canon_id = $1 LIMIT 1)
  UNION (SELECT canon_id FROM user_campaign_state_transitions WHERE canon_id = $1 LIMIT 1)
  UNION (SELECT canon_id FROM user_metrics WHERE canon_id = $1 LIMIT 1)
  UNION SELECT canon_id FROM chain WHERE retired_into IS NULL
)
SELECT h.canon_id, s.devices, s.first_seen, s.last_seen, s.newest_user_id
FROM hits h CROSS JOIN LATERAL (${summarySql('h.canon_id')}) s
WHERE h.canon_id <> ''
  AND NOT EXISTS (SELECT 1 FROM identity_sets r WHERE r.canon_id = h.canon_id AND r.retired_into IS NOT NULL)
ORDER BY s.last_seen DESC NULLS LAST, h.canon_id`,
    values: [search.exact, search.userIds],
  }
}

// A person may hold a user id and no device, so any identifier makes them known.
export function personQuery(canonId: string): SqlQuery {
  return {
    text: `SELECT s.*,
  EXISTS (SELECT 1 FROM identity_identifiers WHERE canon_id = $1) AS has_identifiers,
  EXISTS (SELECT 1 FROM user_campaign_state_transitions WHERE canon_id = $1) AS has_entries,
  EXISTS (SELECT 1 FROM user_metrics WHERE canon_id = $1) AS has_metrics
FROM (${summarySql('$1')}) s`,
    values: [canonId],
  }
}

/**
 * The person's devices, each shown with the user id of their set: the graph keeps no pairing of a
 * device with the user id it was seen with, and a set holds at most one user id (decision 0050).
 */
export function identitiesQuery(canonId: string): SqlQuery {
  return {
    text: `SELECT d.identifier_value AS domain_userid,
  (SELECT u.identifier_value FROM identity_identifiers u WHERE u.canon_id = $1 AND u.identifier_type = 'user_id'
   ORDER BY u.updated_at DESC, u.identifier_value LIMIT 1) AS user_id,
  ${epochMs('d.created_at')} AS first_seen, ${epochMs('d.updated_at')} AS last_seen,
  count(*) OVER ()::int AS total
FROM identity_identifiers d WHERE d.canon_id = $1 AND d.identifier_type = 'domain_userid'
ORDER BY d.updated_at DESC, d.identifier_value
LIMIT ${PAGE_SIZE}`,
    values: [canonId],
  }
}

/**
 * CUS-FR-06. The newest 50 entries by the time each entered, with the transitions at each entry's
 * latest event time, so that the last step's ties are broken in code against the journey's tree.
 */
export function entriesQuery(canonId: string): SqlQuery {
  return {
    text: `WITH t AS (
  SELECT campaign_id, entry_id, node_id, node_type, event_timestamp, transitioned_at
  FROM user_campaign_state_transitions WHERE canon_id = $1
),
entries AS (
  SELECT campaign_id, entry_id,
    coalesce(min(event_timestamp) FILTER (WHERE node_type = 'setup'), min(event_timestamp)) AS entered,
    max(event_timestamp) AS last_at,
    count(*) OVER ()::int AS total
  FROM t GROUP BY campaign_id, entry_id
  ORDER BY entered DESC, campaign_id, entry_id
  LIMIT ${PAGE_SIZE}
)
SELECT e.campaign_id, e.entry_id, e.entered, e.total, c.name AS campaign_name, c.created_user,
  t.node_id, t.node_type, ${epochMs('t.transitioned_at')} AS written_at
FROM entries e
JOIN t ON t.campaign_id = e.campaign_id AND t.entry_id = e.entry_id AND t.event_timestamp = e.last_at
LEFT JOIN campaigns c ON c.id = e.campaign_id
ORDER BY e.entered DESC, e.campaign_id, e.entry_id, t.node_id`,
    values: [canonId],
  }
}

export function metricsQuery(canonId: string): SqlQuery {
  return {
    text: `SELECT m.metric_id, m.series_clock, m.buckets, d.event_name, e.display_name AS event_display_name,
  d.agg_operator, d.agg_field, d.retention_ms, d.processing_mode
FROM user_metrics m JOIN user_metric_definitions d ON d.id = m.metric_id
LEFT JOIN user_events e ON e.event_name = d.event_name
WHERE m.canon_id = $1
ORDER BY m.series_clock DESC, m.metric_id`,
    values: [canonId],
  }
}

export function text(row: Row, column: string): string {
  const value = row[column]
  if (typeof value !== 'string') throw new Error(`Expected text in ${column}, got ${typeof value}.`)
  return value
}

export function textOrNull(row: Row, column: string): string | null {
  return row[column] === null || row[column] === undefined ? null : text(row, column)
}

// node-postgres returns bigint columns as strings.
export function integerOrNull(row: Row, column: string): number | null {
  const value = row[column]
  if (value === null || value === undefined) return null
  const number = typeof value === 'number' ? value : typeof value === 'string' || typeof value === 'bigint' ? Number(value) : NaN
  if (!Number.isSafeInteger(number)) throw new Error(`Expected an integer in ${column}, got ${String(value)}.`)
  return number
}

export function integer(row: Row, column: string): number {
  const value = integerOrNull(row, column)
  if (value === null) throw new Error(`Expected an integer in ${column}, got null.`)
  return value
}

export function parseSummary(row: Row, canonId: string): PersonSummary {
  return {
    canonId,
    newestUserId: textOrNull(row, 'newest_user_id'),
    devices: integer(row, 'devices'),
    firstSeen: integerOrNull(row, 'first_seen'),
    lastSeen: integerOrNull(row, 'last_seen'),
  }
}

export function parseSearchRows(rows: readonly Row[]): PersonSummary[] {
  return rows.map((row) => parseSummary(row, text(row, 'canon_id')))
}

/** Null when the person id appears nowhere: no identity, no transition, no metric. */
export function parsePerson(rows: readonly Row[], canonId: string): PersonSummary | null {
  const [row] = rows
  if (row === undefined) return null
  const summary = parseSummary(row, canonId)
  return row.has_identifiers === true || row.has_entries === true || row.has_metrics === true ? summary : null
}

export function parseIdentities(rows: readonly Row[]): Shown<Identity> {
  const total = rows.length === 0 ? 0 : integer(rows[0], 'total')
  return {
    rows: rows.map((row) => ({
      deviceId: text(row, 'domain_userid'),
      userId: textOrNull(row, 'user_id'),
      firstSeen: integerOrNull(row, 'first_seen'),
      lastSeen: integerOrNull(row, 'last_seen'),
    })),
    more: Math.max(0, total - rows.length),
  }
}

// node-postgres parses jsonb. A driver that hands back the text gets it parsed here.
function json(value: unknown): unknown {
  if (typeof value !== 'string') return value
  try {
    return JSON.parse(value)
  } catch {
    return undefined
  }
}

/** A series whose buckets do not parse reads "Not available". The other rows still show. */
export function parseMetricRows(rows: readonly Row[]): MetricRow[] {
  return rows.map((row) => {
    const fn = parseMetricFunction(row.agg_operator)
    const asOf = integer(row, 'series_clock')
    const buckets = parseBuckets(json(row.buckets))
    return {
      metricId: text(row, 'metric_id'),
      label: metricLabel(text(row, 'event_name'), textOrNull(row, 'event_display_name'), fn, textOrNull(row, 'agg_field')?.trim() || null, integer(row, 'retention_ms')),
      asOf,
      paused: row.processing_mode === 'PAUSED',
      value: buckets === null ? { kind: 'not-available' } : metricValue(fn, buckets, asOf),
    }
  })
}
