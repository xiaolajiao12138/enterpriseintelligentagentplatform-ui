#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
output="${NEWPLATFORM_OPERATIONS_SQL_EVIDENCE_DIR:-$root/evidence/operations-ui-20261104/sql}"
mkdir -p "$output"
java_home="$(/usr/libexec/java_home -v 21)"
export JAVA_HOME="$java_home"
"$JAVA_HOME/bin/java" -version > "$output/java-version.log" 2>&1
image="newplatform-pg924:9.2.4"
expected_image="sha256:0454315b8c54c3bc11e76724cfe2a8235516fc5bb0608408af2f780819b52386"
docker_endpoint="${DOCKER_HOST:-$(docker context inspect --format '{{.Endpoints.docker.Host}}')}"
if [[ "$docker_endpoint" != "unix://$HOME/.docker/run/docker.sock" ]]; then
  printf '%s\n' 'SQL探针仅获准使用本机Docker Desktop unix socket。' >&2
  exit 2
fi
# 固定本脚本后续调用的目标，避免 DOCKER_CONTEXT 覆盖已校验的本机 socket。
export DOCKER_HOST="$docker_endpoint"
unset DOCKER_CONTEXT
actual_image="$(docker image inspect "$image" --format '{{.Id}}')"
if [[ "$actual_image" != "$expected_image" ]]; then
  printf '%s\n' '临时SQL验证镜像与授权摘要不符。' >&2
  exit 2
fi

# 复用已打包应用的依赖，不联系 Maven 或其他网络源。
/usr/bin/python3 - "$root/server/target/newplatform-server-1.0.0.jar" "$output/application" "$output/dependencies.classpath" <<'PY'
import pathlib, sys, zipfile
jar, destination, classpath_file = map(pathlib.Path, sys.argv[1:])
destination.mkdir(parents=True, exist_ok=True)
with zipfile.ZipFile(jar) as archive:
    for item in archive.infolist():
        if item.filename.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/")):
            archive.extract(item, destination)
classes = destination / "BOOT-INF/classes"
libraries = sorted((destination / "BOOT-INF/lib").glob("*.jar"))
classpath_file.write_text(":".join([str(classes), *(str(path) for path in libraries)]))
if not libraries:
    raise SystemExit("packaged application libraries are missing")
PY

mkdir -p "$output/classes"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -cp "$output/application/BOOT-INF/classes:$(cat "$output/dependencies.classpath")" \
  -d "$output/classes" scripts/verification/operations/OperationsOrganizationScopeProbe.java > "$output/javac.log" 2>&1
"$JAVA_HOME/bin/java" -cp "$output/classes:$(cat "$output/dependencies.classpath")" \
  com.shenzhenenergy.newplatform.operations.OperationsOrganizationScopeProbe "$output/operations-org-scope.sql" \
  > "$output/bound-sql.log" 2>&1

container_id=""
cleanup() {
  if [[ -n "$container_id" ]]; then
    docker rm --force --volumes "$container_id" > "$output/container-cleanup.log" 2>&1
    container_id=""
  fi
}
trap cleanup EXIT
container_name="operations-org-scope-20261104-$$"
probe_password="$(/usr/bin/uuidgen)"
container_id="$(docker run --detach --network none --name "$container_name" \
  --label codex.task=operations-org-scope-20261104 --env POSTGRES_PASSWORD="$probe_password" "$expected_image")"
printf '%s\n' "$container_id" > "$output/container-id.txt"
ready=false
for attempt in $(seq 1 30); do
  if docker exec --env PGPASSWORD="$probe_password" "$container_id" psql -U postgres -d postgres -Atqc 'SELECT 1' > "$output/container-ready.log" 2>&1; then
    ready=true
    break
  fi
  sleep 1
done
if [[ "$ready" != true ]]; then
  docker logs "$container_id" > "$output/container.log" 2>&1
  printf '%s\n' '任务自身临时PG9.2.4容器未就绪。' >&2
  exit 1
fi
docker inspect "$container_id" --format '{{json .HostConfig.NetworkMode}} {{json .HostConfig.PortBindings}} {{json .Mounts}}' > "$output/container-isolation.log"
docker exec -i --env PGPASSWORD="$probe_password" "$container_id" psql -X -q -A -t -v ON_ERROR_STOP=1 -U postgres -d postgres \
  < "$output/operations-org-scope.sql" > "$output/sql-results.log" 2>&1
/usr/bin/python3 - "$output" <<'PY' > "$output/assertions.log" 2>&1
import json, pathlib, sys
out = pathlib.Path(sys.argv[1])
rows = {}
version = None
checks = 0
for line in (out / "sql-results.log").read_text().splitlines():
    if line.startswith("server-version|"):
        version = line.split("|", 1)[1]
    elif "|" in line:
        label, payload = line.split("|", 1)
        rows.setdefault(label, []).append(json.loads(payload))
def check(ok, message):
    global checks
    checks += 1
    if not ok: raise AssertionError(message)
def ids(label): return [row["id"] for row in rows.get(label, [])]
check(version is not None and version.startswith("PostgreSQL 9.2.4 "), "target database must be PostgreSQL 9.2.4")
check(ids("queryUsage:root") == ["call-grand", "call-child", "call-root"], "usage parent must include valid descendants, unique call IDs")
check(rows["countUsage:root"][0]["count"] == 3, "usage query/count subtree agreement")
check(rows["usageSummary:root"][0]["calls"] == 3 and rows["usageSummary:root"][0]["tokens"] == 60, "usage summary subtree")
check([row["label"] for row in rows["usageTrend:root"]] == ["2026-01-01", "2026-01-02", "2026-01-03"], "usage trend subtree")
check({row["label"] for row in rows["usageRanking:root"]} == {"model-r", "model-c", "model-g"}, "usage ranking subtree")
check(ids("queryAudits:root") == ["audit-grand", "audit-child", "audit-root"], "audit query subtree")
check(rows["countAudits:root"][0]["count"] == 3, "audit query/count subtree agreement")
check(ids("queryAudits:audit-mcp") == ["audit-child", "audit-root"], "MCP filter retains subtree and MCP constraints")
check(ids("queryTraces:root") == ["run-current", "run-fallback", "run-snapshot"], "trace snapshot priority and current membership fallback")
check(rows["countTraces:root"][0]["count"] == 3, "trace query/count subtree agreement")
for state in ["disabled", "absent", "unsynced", "deleted", "missing"]:
    check(ids("queryUsage:invalid-" + state) == [], "invalid organization start must not fall back to all usage: " + state)
check(ids("queryUsage:child") == ["call-grand", "call-child"], "child organization includes grandchild but excludes parent")
check(ids("queryUsage:grand") == ["call-grand", "call-child"], "leaf organization uses stored multi-organization snapshots")
check(ids("queryUsage:cycle") == ["call-other"] and rows["countUsage:cycle"][0]["count"] == 1, "cyclic hierarchy terminates and does not duplicate calls")
for statement, expected in {
    "queryUsage": ["call-grand", "call-child", "call-root"],
    "queryAudits": ["audit-grand", "audit-child", "audit-root"],
    "queryTraces": ["run-current", "run-fallback", "run-snapshot"],
}.items():
    check(ids(statement + ":page-1") == expected[:2], statement + " first page contains two subtree records")
    check(ids(statement + ":page-2") == expected[2:], statement + " second page has no duplicate or missing record")
check(len(ids("queryUsage:unfiltered")) == 5, "omitted organization retains unfiltered valid usage")
check(len(ids("queryAudits:unfiltered")) == 4, "omitted organization retains unfiltered valid audits")
check(len(ids("queryTraces:unfiltered")) == 5, "omitted organization retains unfiltered valid traces")
print("OPERATIONS_ORG_SQL_PASSED checks=%d database=PostgreSQL-%s mapper=ACTUAL_BOUND_SQL" % (checks, version.split()[1]))
PY
