#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../../../.." && pwd)"
cd "$root"
jdk="${NEWPLATFORM_JAVA_HOME:-/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home}"
output="${KNOWLEDGE_VECTOR_SQL_EVIDENCE_DIR:-$root/evidence/knowledge-vector-20261105/sql/final-green}"
mkdir -p "$output/classes" "$output/dependencies"
shasum -a 256 \
  server/src/main/resources/mapper/assets/KnowledgeBaseDefinitionMapper.xml \
  server/src/main/resources/mapper/knowledge/KnowledgeMapper.xml \
  db/008_knowledge_chunk_strategy.sql \
  db/009_knowledge_vector_connection.sql \
  > "$output/source-state.sha256"
/usr/bin/python3 - "$output" <<'PY'
import pathlib, sys, zipfile
output = pathlib.Path(sys.argv[1])
paths = []
with zipfile.ZipFile('server/target/newplatform-server-1.0.0.jar') as jar:
    for name in jar.namelist():
        if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
            target = output / 'dependencies' / pathlib.PurePosixPath(name).name
            if not target.exists():
                target.write_bytes(jar.read(name))
            paths.append(str(target))
(output / 'dependencies.classpath').write_text(':'.join(paths))
PY
classpath="server/target/classes:$(<"$output/dependencies.classpath")"
"$jdk/bin/javac" --release 21 -encoding UTF-8 -cp "$classpath" -d "$output/classes" \
  scripts/verification/knowledge/vector/VectorSqlProbe.java
"$jdk/bin/java" -cp "$output/classes:$classpath" com.shenzhenenergy.newplatform.knowledge.VectorSqlProbe "$output"
endpoint='unix:///var/run/docker.sock'
if [[ -S "$HOME/.docker/run/docker.sock" ]]; then endpoint="unix://$HOME/.docker/run/docker.sock"; fi
image="$(docker --host "$endpoint" image inspect newplatform-pg924:9.2.4 --format '{{.Id}}')"
password="$(/usr/bin/uuidgen)"
name="knowledge-vector-sql-$(/usr/bin/uuidgen | tr '[:upper:]' '[:lower:]')"
container_id=''
cleanup() {
  if [[ -n "$container_id" ]]; then docker --host "$endpoint" rm --force --volumes "$container_id" > "$output/container-cleanup.log" 2>&1; fi
}
trap cleanup EXIT
container_id="$(docker --host "$endpoint" run --detach --network none --name "$name" --label codex.task=knowledge-vector-sql-20261105 --env POSTGRES_PASSWORD="$password" "$image")"
docker --host "$endpoint" inspect "$container_id" --format '{{json .HostConfig.NetworkMode}} {{json .HostConfig.PortBindings}} {{json .Mounts}} {{.Image}}' > "$output/container-isolation.log"
ready=false
for attempt in $(seq 1 30); do
  if docker --host "$endpoint" exec --env PGPASSWORD="$password" "$container_id" psql -X -U postgres -d postgres -Atqc 'SELECT 1' > "$output/container-ready.log" 2>&1; then ready=true; break; fi
  sleep 1
done
if [[ "$ready" != true ]]; then docker --host "$endpoint" logs "$container_id" > "$output/container.log" 2>&1; exit 1; fi
docker --host "$endpoint" exec -i --env PGPASSWORD="$password" "$container_id" psql -X -q -A -t -v ON_ERROR_STOP=1 -U postgres -d postgres < "$output/vector.sql" > "$output/sql-results.log" 2>&1
rg '^KNOWLEDGE_VECTOR_SQL_PASSED ' "$output/sql-results.log"
