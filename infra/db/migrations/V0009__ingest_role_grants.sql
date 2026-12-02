-- The data ingestion service (decision 0057) connects as ingest. It reads the source keys, the event catalog, and the
-- import scopes and record types, and creates and confirms import runs. It writes no key and no other table.
-- CloudNativePG creates the role from the cluster's managed roles (infra/k8s/data/postgres.yaml) before this runs.
GRANT SELECT ON ingestion_source_keys, user_events, import_source_scopes, import_record_types,
  import_record_type_versions TO ingest;
GRANT SELECT, INSERT, UPDATE ON import_runs TO ingest;
