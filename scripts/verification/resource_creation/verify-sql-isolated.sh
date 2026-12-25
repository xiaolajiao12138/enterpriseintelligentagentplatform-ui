#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)
cd "$root"
probe_stamp=$(date -u +%Y%m%dT%H%M%SZ)
evidence_dir="${CREATION_SQL_EVIDENCE:-$root/evidence/continuation-sql-$probe_stamp}"
image="${CREATION_POSTGRES_IMAGE:-newplatform-pg924:9.2.4}"
docker image inspect "$image" >/dev/null
mkdir -p "$evidence_dir" "$root/runtime"
private_dir=$(mktemp -d "$root/runtime/creation-sql.XXXXXX")
chmod 700 "$private_dir"
umask 077
printf 'POSTGRES_PASSWORD=%s\n' "$(openssl rand -hex 24)" > "$private_dir/postgres.env"
probe_container=''
cleanup_probe() {
  if [ -n "$probe_container" ]; then
    docker logs "$probe_container" > "$evidence_dir/postgres.log" 2>&1 || true
    docker rm --force --volumes "$probe_container" > "$evidence_dir/cleanup.log" 2>&1 || true
  fi
  rm -f "$private_dir/postgres.env"
  rmdir "$private_dir"
}
trap cleanup_probe EXIT
probe_container=$(docker run --detach --network none --label hifox.scope=creation-sql-verification --env-file "$private_dir/postgres.env" "$image")
printf '%s\n' "$probe_container" > "$evidence_dir/container-id.txt"
printf 'image=%s\nnetwork=none\nschema=creation_probe\n' "$image" > "$evidence_dir/target.txt"
ready=false
for attempt in $(seq 1 60); do
  if docker exec "$probe_container" psql -X -U postgres -d postgres -Atqc 'SELECT version()' > "$evidence_dir/database-version.txt" 2>/dev/null; then ready=true; break; fi
  sleep 0.25
done
if [ "$ready" != true ]; then printf 'PostgreSQL did not become ready\n' >&2; exit 1; fi
{
  printf 'CREATE SCHEMA creation_probe; SET search_path=creation_probe,public;\n'
  cat db/002_relational/create/*.sql db/002_relational/constraints/*.sql db/005_conversational_creation.sql db/006_creation_interaction_relation.sql
} | docker exec -i "$probe_container" psql -X -U postgres -d postgres -v ON_ERROR_STOP=1 > "$evidence_dir/ddl.log" 2>&1
docker exec -i "$probe_container" psql -X -U postgres -d postgres -v ON_ERROR_STOP=1 < scripts/verification/resource_creation/SqlIsolationProbe.sql > "$evidence_dir/checks.log" 2>&1
concurrent_sql="SET search_path=creation_probe,public; WITH applied AS (UPDATE runtime_creation_proposal SET row_version=row_version+1,updated_at=now() WHERE id='probe-proposal' AND row_version=2 AND status_cd='VALID' RETURNING id) SELECT count(*) FROM applied;"
docker exec "$probe_container" psql -X -qAt -U postgres -d postgres -v ON_ERROR_STOP=1 -c "$concurrent_sql" > "$evidence_dir/cas-first.txt" 2>&1 &
first_child=$!
docker exec "$probe_container" psql -X -qAt -U postgres -d postgres -v ON_ERROR_STOP=1 -c "$concurrent_sql" > "$evidence_dir/cas-second.txt" 2>&1 &
second_child=$!
wait "$first_child"
wait "$second_child"
concurrent_counts=$(cat "$evidence_dir/cas-first.txt" "$evidence_dir/cas-second.txt" | sort | tr '\n' ',')
if [ "$concurrent_counts" != '0,1,' ]; then printf 'Concurrent CAS unexpected result: %s\n' "$concurrent_counts" >&2; exit 1; fi
printf 'concurrent-cas-one-winner=PASS\n' > "$evidence_dir/concurrency.txt"
docker restart --time 5 "$probe_container" > "$evidence_dir/restart.txt"
ready=false
for attempt in $(seq 1 60); do
  if docker exec "$probe_container" psql -X -qAt -U postgres -d postgres -v ON_ERROR_STOP=1 -c "SET search_path=creation_probe,public; SELECT (SELECT row_version FROM runtime_creation_proposal WHERE id='probe-proposal')::text || ':' || (SELECT step_status FROM runtime_creation_step WHERE id='probe-step');" > "$evidence_dir/restart-readback.txt" 2>/dev/null; then ready=true; break; fi
  sleep 0.25
done
if [ "$ready" != true ] || [ "$(cat "$evidence_dir/restart-readback.txt")" != '3:SUCCEEDED' ]; then printf 'PostgreSQL restart readback failed\n' >&2; exit 1; fi
printf 'postgres-restart-persists-proposal-and-receipt=PASS\n' > "$evidence_dir/restart-check.txt"
shasum -a 256 db/005_conversational_creation.sql db/006_creation_interaction_relation.sql server/src/main/resources/mapper/runtime/CreationMapper.xml scripts/verification/resource_creation/SqlIsolationProbe.sql > "$evidence_dir/source-sha256.txt"
cleanup_probe
trap - EXIT
printf 'CREATION_SQL_ISOLATION_PASSED checks=14 application=NOT_EXECUTED provider=NOT_EXECUTED browser=NOT_EXECUTED evidence=%s\n' "$evidence_dir" | tee "$evidence_dir/result.txt"
