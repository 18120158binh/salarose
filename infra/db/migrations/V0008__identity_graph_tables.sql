-- #8. The identity graph's tables (decision 0060, docs/internal/architecture/components/identity/identity-graph.md).
-- Postgres holds the graph; the event parse job's stitcher caches it. identity_identifiers maps each identifier to
-- the live root of its set. identity_sets holds one row per root, live or retired: a merge locks the rows of both
-- roots in canon_id order, and a retired root points at its winner. identity_merges holds one record per merge; a
-- root is retired once, so the retired root is the key and a replayed causing event cannot add a second record
-- (IDG-FR-09, IDG-FR-12). identity_graph stays until its readers move; a later migration drops it. The tables are
-- new and empty, and no publication covers them.
CREATE TABLE IF NOT EXISTS identity_sets (
    canon_id text PRIMARY KEY CHECK (canon_id <> ''),
    retired_into text REFERENCES identity_sets(canon_id),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    retired_at TIMESTAMP WITH TIME ZONE,
    CHECK ((retired_into IS NULL) = (retired_at IS NULL)),
    CHECK (retired_into IS DISTINCT FROM canon_id)
);

CREATE TABLE IF NOT EXISTS identity_identifiers (
    identifier_type text NOT NULL CHECK (identifier_type IN ('user_id', 'domain_userid', 'email', 'phone')),
    identifier_value text NOT NULL CHECK (identifier_value <> ''),
    canon_id text NOT NULL REFERENCES identity_sets(canon_id),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    primary key (identifier_type, identifier_value)
);

CREATE INDEX IF NOT EXISTS idx_identity_identifiers_canon ON identity_identifiers (canon_id, identifier_type);

CREATE TABLE IF NOT EXISTS identity_merges (
    retired_canon_id text PRIMARY KEY REFERENCES identity_sets(canon_id),
    merge_id uuid NOT NULL UNIQUE,
    winning_canon_id text NOT NULL REFERENCES identity_sets(canon_id),
    cause_event_id uuid NOT NULL,
    cause_event_timestamp TIMESTAMP WITH TIME ZONE NOT NULL,
    linking_identifiers jsonb NOT NULL CHECK (jsonb_typeof(linking_identifiers) = 'array'),
    merged_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CHECK (winning_canon_id <> retired_canon_id)
);

CREATE INDEX IF NOT EXISTS idx_identity_merges_cause_event ON identity_merges (cause_event_id);
