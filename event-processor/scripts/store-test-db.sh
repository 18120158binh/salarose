#!/usr/bin/env bash
# Prepares the databases the Postgres store tests run against, in an empty Postgres the caller provides: store_main,
# migrated from infra/db/migrations by Flyway with the image and command of the migration Job
# (infra/k8s/data/db-migrate.yaml) and owned by cdp, and store_import, built from infra/db/import-store/schema.sql
# and owned by cdp_import, the way the Job import-store-ddl builds it. Needs docker, and a Postgres whose superuser
# postgres signs in without a password. It drops and recreates both databases and the roles cdp, cdp_import, and
# ingest, which the cluster cdp-pg creates from its managed roles (infra/k8s/data/postgres.yaml) and V0009 grants to.
#
#   docker run -d --name store-pg -p 55434:5432 -e POSTGRES_HOST_AUTH_METHOD=trust postgres:16
#   STORE_TEST_PG_PORT=55434 bash event-processor/scripts/store-test-db.sh
#   STORE_TEST_PG=localhost:55434 ./event-processor/mvnw -f event-processor/pom.xml test
#
# Without STORE_TEST_PG the store tests are skipped. STORE_TEST_PG_REQUIRED=true makes them fail instead; CI sets it.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
DB_DIR="$ROOT/infra/db"
JOB="$ROOT/infra/k8s/data/db-migrate.yaml"
PG_IMAGE=${PG_IMAGE:-postgres:16}
PORT=${STORE_TEST_PG_PORT:-5432}
FLYWAY_IMAGE=$(sed -n 's/^ *image: *\(flyway\/flyway:.*\)$/\1/p' "$JOB")
JOB_COMMAND=$(sed -n 's/^ *command: \["sh", "-c", "\(.*\)"\]$/\1/p' "$JOB")
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
fail() { echo "FAIL: $*" >&2; exit 1; }

[[ -n $FLYWAY_IMAGE && -n $JOB_COMMAND ]] || fail "could not read the Job's image and command from $JOB"

sql() { # role database, SQL on stdin
  docker run --rm -i --network host -e PGOPTIONS=-cclient_min_messages=warning "$PG_IMAGE" psql -X -q -v ON_ERROR_STOP=1 \
    -h localhost -p "$PORT" -U "$1" -d "$2"
}

sql postgres postgres <<'SQL'
DROP DATABASE IF EXISTS store_main;
DROP DATABASE IF EXISTS store_import;
DROP ROLE IF EXISTS cdp;
DROP ROLE IF EXISTS cdp_import;
DROP ROLE IF EXISTS ingest;
CREATE ROLE cdp LOGIN REPLICATION;
CREATE ROLE cdp_import LOGIN;
CREATE ROLE ingest LOGIN;
CREATE DATABASE store_main OWNER cdp;
CREATE DATABASE store_import OWNER cdp_import;
SQL

cp "$DB_DIR/flyway.toml" "$DB_DIR"/migrations/* "$WORK/"
chmod -R a+rX "$WORK"
migrate_log=$(timeout 300 docker run --rm --network host --user 65534:65534 --read-only --tmpfs /tmp:mode=1777 \
  --tmpfs /work:mode=1777 -v "$WORK:/config:ro" \
  -e FLYWAY_URL="jdbc:postgresql://localhost:$PORT/store_main" -e FLYWAY_USER=cdp \
  -e FLYWAY_CONFIG_FILES=/work/flyway.toml -e FLYWAY_LOCATIONS=filesystem:/work -e REDGATE_DISABLE_TELEMETRY=true \
  --entrypoint sh "$FLYWAY_IMAGE" -c "$JOB_COMMAND" 2>&1) || { echo "$migrate_log"; fail "migrate store_main"; }

docker run --rm -i --network host "$PG_IMAGE" psql -X -q --single-transaction -v ON_ERROR_STOP=1 -h localhost \
  -p "$PORT" -U cdp_import -d store_import <"$DB_DIR/import-store/schema.sql" >/dev/null || fail "build store_import"

echo "ok: store_main migrated and store_import built on localhost:$PORT"
